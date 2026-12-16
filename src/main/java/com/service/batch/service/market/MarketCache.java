package com.service.batch.service.market;

import com.service.batch.service.ReportCache;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletionException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Keep the original timestamp and never promote a fallback to a successful refresh. */
final class MarketCache<T> {
    record Snapshot<T>(T value, Instant loaded, boolean fallback) {
        String notice() {
            return fallback ? "⚠ 이전 조회값 (" + MarketText.KST.format(loaded) + " KST) · " : "";
        }
    }

    static final class MissingQuote extends RuntimeException {}

    private final ReportCache<Snapshot<T>> cache;
    private final LinkedHashMap<String, Snapshot<T>> previous = new LinkedHashMap<>();
    private final int capacity;

    MarketCache(int capacity, Duration ttl) {
        this.capacity = capacity;
        this.cache = new ReportCache<>(capacity, ttl);
    }

    Snapshot<T> get(String key, Supplier<T> load, Predicate<T> reusable) {
        try {
            return cache.get(key, () -> {
                T value = load.get();
                var current = new Snapshot<>(value, Instant.now(), false);
                synchronized (previous) {
                    if (reusable.test(value)) {
                        previous.putLast(key, current);
                        if (previous.size() > capacity) previous.pollFirstEntry();
                    } else {
                        previous.remove(key);
                    }
                }
                return current;
            });
        } catch (RuntimeException failure) {
            if (!temporary(failure)) throw failure;
            synchronized (previous) {
                var last = previous.get(key);
                if (last == null || last.loaded().isBefore(Instant.now().minusSeconds(300))
                        || !reusable.test(last.value())) throw failure;
                return new Snapshot<>(last.value(), last.loaded(), true);
            }
        }
    }

    static boolean temporary(RuntimeException failure) {
        Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
        return cause instanceof ResourceAccessException || cause instanceof MissingQuote
                || (cause instanceof RestClientResponseException response &&
                (response.getStatusCode().is5xxServerError() || response.getStatusCode().value() == 429));
    }
}

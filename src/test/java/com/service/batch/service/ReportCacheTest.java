package com.service.batch.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ReportCacheTest {
    @Test
    void onlyOneLoaderPerConcurrentKeyAndOtherKeysRunIndependently() throws Exception {
        var cache = new ReportCache<Integer>(2, Duration.ofMinutes(1));
        var count = new AtomicInteger();
        var start = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = IntStream.range(0, 20).mapToObj(i -> executor.submit(() -> cache.get("stock", () -> {
                start.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError();
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
                return count.incrementAndGet();
            }))).toList();
            assertThat(start.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.get("other", () -> 42)).isEqualTo(42);
            release.countDown();
            for (var result : results) assertThat(result.get(2, TimeUnit.SECONDS)).isOne();
            assertThat(count.get()).isOne();
        }
    }
}

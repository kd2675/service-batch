package com.service.batch.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Bounded process-local cache. Only the owner loads a key, never under the map lock. */
public final class ReportCache<T> {
    private final LinkedHashMap<String, Entry<T>> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final int capacity;
    private final long ttl;

    private static final class Entry<T> {
        final CompletableFuture<T> result = new CompletableFuture<>();
        long expires;
    }

    public ReportCache(int capacity, Duration ttl) {
        this.capacity = capacity;
        this.ttl = ttl.toNanos();
    }

    public T get(String key, Supplier<T> load) {
        Entry<T> entry;
        boolean owner = false;
        synchronized (entries) {
            entry = entries.get(key);
            if (entry == null || (entry.result.isDone() && System.nanoTime() - entry.expires >= 0)) {
                if (entry == null && entries.size() >= capacity) {
                    var candidate = entries.entrySet().stream().filter(e -> e.getValue().result.isDone()).findFirst();
                    if (candidate.isEmpty()) throw new IllegalStateException("All report slots busy");
                    entries.remove(candidate.get().getKey());
                }
                entry = new Entry<>();
                entries.put(key, entry);
                owner = true;
            }
        }
        if (owner) {
            try {
                T value = load.get();
                entry.expires = System.nanoTime() + ttl;
                entry.result.complete(value);
            } catch (RuntimeException | Error e) {
                entry.result.completeExceptionally(e);
                synchronized (entries) {
                    entries.remove(key, entry);
                }
                throw e;
            }
        }
        return entry.result.join();
    }
}

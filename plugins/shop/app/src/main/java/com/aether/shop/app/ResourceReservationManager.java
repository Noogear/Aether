package com.aether.shop.app;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** 同时占用一笔订单涉及的资源。只在登记与释放时互斥，异步链结束后归还。 */
final class ResourceReservationManager {
    private final Set<String> occupied = new HashSet<>();

    <T> CompletableFuture<T> submit(List<String> keys, Supplier<CompletableFuture<T>> start) {
        var reserved = List.copyOf(keys);
        String unavailable = acquire(reserved);
        if (unavailable != null) return CompletableFuture.failedFuture(new StaleOffer(unavailable));
        return CompletableFuture.completedFuture(start).thenCompose(Supplier::get).whenComplete((result, failure) -> {
            synchronized (occupied) {
                for (String key : reserved) occupied.remove(key);
            }
        });
    }

    private @org.jspecify.annotations.Nullable String acquire(List<String> keys) {
        synchronized (occupied) {
            for (String key : keys) if (occupied.contains(key)) return key;
            for (String key : keys) occupied.add(key);
            return null;
        }
    }
}

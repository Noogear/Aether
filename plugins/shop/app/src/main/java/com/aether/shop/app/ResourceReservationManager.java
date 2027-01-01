package com.aether.shop.app;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** 同时占用一笔订单涉及的资源。遇争用时按有界 FIFO 短时异步排队，超时或队满快速返回陈旧报价。 */
final class ResourceReservationManager {
    private static final int MAX_WAITERS = 32;

    private static final class Waiter {
        final List<String> keys;
        final CompletableFuture<Void> ready = new CompletableFuture<>();
        boolean granted;
        boolean cancelled;

        Waiter(List<String> keys) { this.keys = keys; }
    }

    private final Set<String> occupied = new HashSet<>();
    private final ArrayDeque<Waiter> queue = new ArrayDeque<>();
    private final IntSupplier waitMillis;

    ResourceReservationManager(IntSupplier waitMillis) { this.waitMillis = waitMillis; }

    <T> CompletableFuture<T> submit(List<String> keys, Supplier<CompletableFuture<T>> start) {
        var reserved = List.copyOf(keys);
        var gate = enter(reserved);
        return gate.thenCompose(v -> CompletableFuture.completedFuture(start).thenCompose(Supplier::get)
                .whenComplete((result, failure) -> release(reserved)));
    }

    private CompletableFuture<Void> enter(List<String> keys) {
        Waiter waiter;
        String conflict;
        int timeout;
        synchronized (occupied) {
            conflict = firstConflict(keys);
            if (conflict == null) {
                occupied.addAll(keys);
                return CompletableFuture.completedFuture(null);
            }
            timeout = waitMillis.getAsInt();
            if (timeout <= 0 || queue.size() >= MAX_WAITERS) {
                return CompletableFuture.failedFuture(new StaleOffer(conflict));
            }
            waiter = new Waiter(keys);
            queue.addLast(waiter);
        }
        armTimeout(waiter, conflict, timeout);
        return waiter.ready;
    }

    private void armTimeout(Waiter waiter, String conflict, int timeout) {
        var timer = new CompletableFuture<Void>().orTimeout(timeout, TimeUnit.MILLISECONDS);
        waiter.ready.whenComplete((v, err) -> timer.complete(null));
        timer.whenComplete((v, err) -> {
            if (err == null) return;
            boolean expired = false;
            synchronized (occupied) {
                if (!waiter.granted && !waiter.cancelled) {
                    waiter.cancelled = true;
                    queue.remove(waiter);
                    expired = true;
                }
            }
            if (expired) {
                waiter.ready.completeExceptionally(new StaleOffer(conflict));
                wakeReady();
            }
        });
    }

    private void release(List<String> keys) {
        synchronized (occupied) {
            for (String key : keys) occupied.remove(key);
        }
        wakeReady();
    }

    private void wakeReady() {
        List<Waiter> ready = null;
        synchronized (occupied) {
            if (queue.isEmpty()) return;
            var blocked = new HashSet<String>(occupied);
            var it = queue.iterator();
            while (it.hasNext()) {
                var w = it.next();
                if (w.cancelled) {
                    it.remove();
                    continue;
                }
                if (disjoint(blocked, w.keys)) {
                    occupied.addAll(w.keys);
                    blocked.addAll(w.keys);
                    w.granted = true;
                    it.remove();
                    if (ready == null) ready = new ArrayList<>(4);
                    ready.add(w);
                } else {
                    blocked.addAll(w.keys);
                }
            }
        }
        if (ready != null) {
            for (var w : ready) w.ready.complete(null);
        }
    }

    private @org.jspecify.annotations.Nullable String firstConflict(List<String> keys) {
        for (String key : keys) {
            if (occupied.contains(key)) return key;
        }
        for (var waiter : queue) {
            if (waiter.cancelled) continue;
            for (String key : keys) {
                if (waiter.keys.contains(key)) return key;
            }
        }
        return null;
    }

    private static boolean disjoint(Set<String> blocked, List<String> keys) {
        for (String key : keys) {
            if (blocked.contains(key)) return false;
        }
        return true;
    }
}

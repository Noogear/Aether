package com.aether.shop.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** 一个市场只有一个可接单实例。卸载立即停止接单，新实例等旧实例的已受理交易完成后再读库。 */
final class MarketSlot {
    final AtomicBoolean expiring = new AtomicBoolean();
    private @Nullable Object generation;
    private volatile @Nullable MarketOrders current;
    private CompletableFuture<Void> drained = CompletableFuture.completedFuture(null);
    private int busy;

    @Nullable MarketOrders current() { return current; }

    Registration mount(BiFunction<CompletableFuture<Void>, ResourceScope, CompletableFuture<MarketOrders>> start) {
        var token = new ResourceScope(error -> org.slf4j.LoggerFactory.getLogger(MarketSlot.class)
                .error("Market registration cleanup failed", error));
        CompletableFuture<Void> previous;
        synchronized (this) {
            if (generation != null) throw new IllegalStateException("Duplicate market");
            generation = token;
            previous = drained;
        }
        CompletableFuture<MarketOrders> task;
        try {
            task = start.apply(previous, token);
        } catch (RuntimeException failure) {
            token.close();
            synchronized (this) { generation = null; }
            throw failure;
        }
        task.whenComplete((board, error) -> {
            token.close();
            synchronized (this) {
                if (generation != token) return;
                if (error == null) current = board;
                else generation = null;
            }
        });
        return () -> {
            synchronized (this) {
                if (generation != token) return;
                generation = null;
                current = null;
            }
            token.close();
            task.cancel(false);
        };
    }

    <T> CompletableFuture<T> submit(MarketOrders board, Supplier<CompletableFuture<T>> work) {
        synchronized (this) {
            if (current != board) return CompletableFuture.failedFuture(new StaleOffer("Market closed"));
            if (busy++ == 0) drained = new CompletableFuture<>();
        }
        return CompletableFuture.completedFuture(work).thenCompose(Supplier::get).whenComplete((v, error) -> release());
    }

    private void release() {
        CompletableFuture<Void> done;
        synchronized (this) {
            if (--busy != 0) return;
            done = drained;
        }
        done.complete(null);
    }
}

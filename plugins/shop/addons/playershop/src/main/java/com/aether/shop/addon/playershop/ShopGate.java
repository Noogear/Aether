package com.aether.shop.addon.playershop;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** 受理与封岛共享临界区。只持有店铺身份，绝不跨异步调用持锁。 */
final class ShopGate {
    private final Map<UUID, CompletableFuture<Void>> busy = new HashMap<>();
    private final Map<UUID, Map<UUID, CompletableFuture<Void>>> islands = new HashMap<>();
    private final Map<UUID, UUID> frozen = new HashMap<>();

    private final Map<UUID, Box> editing = new HashMap<>();

    synchronized boolean blocked(Box box) {
        return busy.containsKey(box.id()) || frozen.containsKey(box.island()) || editing.containsKey(box.id());
    }

    // 只在原生窗口确认打开、当前操作释放店铺前登记。封岛已开始时不能延长本次操作。
    synchronized boolean opened(Box box) {
        return busy.containsKey(box.id()) && !frozen.containsKey(box.island()) && editing.putIfAbsent(box.id(), box) == null;
    }

    synchronized void closed(Box box) {
        editing.remove(box.id(), box);
    }

    <T> CompletableFuture<T> run(Box box, Supplier<CompletableFuture<T>> operation) {
        var done = new CompletableFuture<Void>();
        synchronized (this) {
            if (blocked(box)) return CompletableFuture.failedFuture(new IllegalStateException("Shop busy"));
            busy.put(box.id(), done);
            if (box.island() != null) islands.computeIfAbsent(box.island(), k -> new HashMap<>()).put(box.id(), done);
        }
        return CompletableFuture.completedFuture(box).thenCompose(b -> operation.get()).whenComplete((result, error) -> {
            synchronized (this) {
                busy.remove(box.id());
                if (box.island() != null && islands.get(box.island()).remove(box.id()) != null && islands.get(box.island()).isEmpty()) {
                    islands.remove(box.island());
                }
            }
            done.complete(null);
        });
    }

    synchronized CompletableFuture<Void> freeze(UUID island, UUID operation) {
        if (editing.values().stream().anyMatch(box -> island.equals(box.island()))) {
            throw new IllegalStateException("Close the stock window before changing the island");
        }
        UUID current = frozen.putIfAbsent(island, operation);
        if (current != null && !current.equals(operation)) throw new IllegalStateException("Island already frozen");
        var pending = islands.get(island);
        if (pending == null) return CompletableFuture.completedFuture(null);
        return CompletableFuture.allOf(pending.values().toArray(CompletableFuture[]::new));
    }

    synchronized void release(UUID island, UUID operation, java.util.List<Box> active, java.util.function.Consumer<Box> publish) {
        if (!operation.equals(frozen.get(island))) return;
        // 上次中断前已恢复的店铺不再携带操作号，必须按整岛已提交状态发布。
        active.forEach(publish);
        frozen.remove(island);
    }
}

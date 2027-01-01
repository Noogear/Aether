package com.aether.shop.addon.playershop;

import com.aether.gameplay.economy.CurrencyId;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import static org.junit.jupiter.api.Assertions.*;

final class ShopGateTest {
    private final ShopGate gate = new ShopGate();
    private final UUID world = UUID.randomUUID(), island = UUID.randomUUID(), op = UUID.randomUUID();

    private Box box(int pos) {
        return new Box(UUID.randomUUID(), UUID.randomUUID(), island, new Box.Address(world, pos, pos, "CHEST"),
                new Box.Terms("item", CurrencyId.of("coins"), 10, 5, false), 1);
    }

    @Test void sameShopExclusiveOtherStoreParallelFreezeWaitsForLastOperation() {
        var a = box(1);
        var b = box(2);
        var slow = new CompletableFuture<Boolean>();
        var first = gate.run(a, () -> slow);
        assertThrows(CompletionException.class, () -> gate.run(a, () -> fail("last item sold twice")).join());
        assertTrue(gate.run(b, () -> CompletableFuture.completedFuture(true)).join());
        var drain = gate.freeze(island, op);
        assertFalse(drain.isDone());
        assertTrue(gate.blocked(b));
        assertFalse(gate.opened(a));
        slow.complete(true);
        assertTrue(first.join());
        assertTrue(drain.isDone());
        gate.release(island, UUID.randomUUID(), java.util.List.of(), b1 -> fail());
        assertTrue(gate.blocked(a));
        gate.release(island, op, java.util.List.of(), b1 -> fail());
        assertFalse(gate.blocked(b));
    }

    @Test void managementWindowExcludesMutationUntilOwnerCloses() {
        var a = box(1);
        assertTrue(gate.run(a, () -> CompletableFuture.completedFuture(gate.opened(a))).join());
        assertThrows(IllegalStateException.class, () -> gate.freeze(island, op));
        gate.closed(a.change(1, 0, true));
        assertTrue(gate.blocked(a));
        gate.closed(a);
        assertFalse(gate.blocked(a));
        assertTrue(gate.freeze(island, op).isDone());
    }

    @Test void refusedOperationDoesNotPoisonQueue() {
        var a = box(1);
        assertThrows(CompletionException.class, () -> gate.run(a, () -> { throw new IllegalArgumentException(); }).join());
        assertFalse(gate.blocked(a));
        assertTrue(gate.freeze(island, op).isDone());
    }
}

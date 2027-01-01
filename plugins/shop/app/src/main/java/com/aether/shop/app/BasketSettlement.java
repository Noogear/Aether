package com.aether.shop.app;

import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.app.ShopIntent.Order;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/** 取走背包选中物品前先整篮落盘。物品离开背包后，唯一的持有凭据只能被退回或被交易原子接管。 */
record BasketSettlement(ShopSettlement shop, UUID owner) {
    record StagedItem(UUID operation, String payload) {}
    record Held(StagedItem stack, UUID ticket) {}

    /** 单项暂存扣物（用于拍卖上架与单笔求购交付）。 */
    CompletableFuture<@Nullable Held> acquireOne(StagedItem stack, Supplier<CompletableFuture<Boolean>> drain) {
        return acquirePartial(List.of(stack), () -> drain.get().thenApply(ok -> {
            var bits = new BitSet(1);
            if (Boolean.TRUE.equals(ok)) bits.set(0);
            return bits;
        })).thenApply(rows -> rows.isEmpty() ? null : rows.getFirst());
    }

    /** 容错扣物：仅将实际取走的槽位转入 HELD，中途变动的槽位对应票据在同一事务内作废。 */
    CompletableFuture<List<Held>> acquirePartial(List<StagedItem> stacks, Supplier<CompletableFuture<BitSet>> drain) {
        var db = shop.journal().pool();
        var items = shop.journal().items();
        return db.writeAsync(s -> {
            var tickets = new ArrayList<Held>(stacks.size());
            for (var stack : stacks) {
                UUID ticket = items.reserve(s, owner, stack.operation().toString(), "basket", stack.payload());
                tickets.add(new Held(stack, ticket));
            }
            return List.copyOf(tickets);
        }).thenCompose(tickets -> CompletableFuture.completedFuture(drain).thenCompose(Supplier::get)
                .thenCompose(taken -> db.writeAsync(s -> {
                    var kept = new ArrayList<Held>(tickets.size());
                    for (int i = 0; i < tickets.size(); i++) {
                        var held = tickets.get(i);
                        boolean ok = taken != null && taken.get(i);
                        if (!items.transition(s, held.ticket(), State.TAKING, ok ? State.HELD : State.VOID, owner.toString())) {
                            throw new IllegalStateException("Basket handoff lost " + held.ticket());
                        }
                        if (ok) kept.add(held);
                    }
                    return List.copyOf(kept);
                })).exceptionallyCompose(error -> db.writeAsync(s -> {
                    for (var held : tickets) items.freeze(s, held.ticket());
                    return tickets;
                }).handle((ignored, failure) -> {
                    if (failure != null) error.addSuppressed(failure);
                    throw new CompletionException(error);
                })));
    }

    /** 在同一事务内注销原栈，两个子栈各自只有一张持有凭据。 */
    CompletableFuture<List<Held>> split(Held original, StagedItem first, StagedItem rest) {
        var items = shop.journal().items();
        return shop.journal().pool().writeAsync(s -> {
            items.consumeHeld(s, original.ticket(), owner, original.stack().operation().toString(),
                    "basket", original.stack().payload());
            var parts = new ArrayList<Held>(2);
            for (var stack : List.of(first, rest)) {
                var id = items.reserve(s, owner, stack.operation().toString(), "basket", stack.payload());
                if (!items.transition(s, id, State.TAKING, State.HELD, owner.toString())) throw new StaleOffer("basket split");
                parts.add(new Held(stack, id));
            }
            return List.copyOf(parts);
        });
    }

    CompletableFuture<Boolean> release(Held held) {
        return shop.journal().items().transition(held.ticket(), State.HELD, State.READY, owner.toString());
    }

    CompletableFuture<ShopIntent> sell(Held held, Order order, Supplier<CompletableFuture<Boolean>> admit) {
        if (!owner.equals(order.quote().player()) || !held.stack().operation().equals(order.quote().operation())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Wrong basket owner or operation"));
        }
        return shop.trade(order, held.ticket(), admit);
    }
}

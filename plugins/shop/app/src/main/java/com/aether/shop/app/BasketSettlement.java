package com.aether.shop.app;

import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.app.ShopIntent.Order;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** 取走背包选中物品前先整篮落盘。物品离开背包后，唯一的持有凭据只能被退回或被交易原子接管。 */
record BasketSettlement(ShopSettlement shop, UUID owner) {
    record StagedItem(UUID operation, String payload) {}
    record Held(StagedItem stack, UUID ticket) {}

    CompletableFuture<List<Held>> acquire(List<StagedItem> stacks, Supplier<CompletableFuture<Boolean>> drain) {
        var db = shop.journal().pool();
        var items = shop.journal().items();
        return db.writeAsync(s -> {
            var tickets = new ArrayList<Held>();
            for (var stack : stacks) {
                UUID ticket = items.reserve(s, owner, stack.operation().toString(), "basket", stack.payload());
                tickets.add(new Held(stack, ticket));
            }
            return List.copyOf(tickets);
        }).thenCompose(tickets -> CompletableFuture.completedFuture(drain).thenCompose(Supplier::get)
                .thenCompose(taken -> db.writeAsync(s -> {
                    var next = taken ? State.HELD : State.VOID;
                    for (var held : tickets) {
                        if (!items.transition(s, held.ticket(), State.TAKING, next, owner.toString())) {
                            throw new IllegalStateException("Basket handoff lost " + held.ticket());
                        }
                    }
                    return taken ? tickets : List.<Held>of();
                })).exceptionallyCompose(error -> db.writeAsync(s -> {
                    for (var held : tickets) items.freeze(s, held.ticket());
                    return tickets;
                }).handle((ignored, failure) -> {
                    if (failure != null) error.addSuppressed(failure);
                    throw new java.util.concurrent.CompletionException(error);
                })));
    }

    /** 在同一事务内注销原栈，两个子栈各自只有一张持有凭据。 */
    CompletableFuture<List<Held>> split(Held original, StagedItem first, StagedItem rest) {
        var items = shop.journal().items();
        return shop.journal().pool().writeAsync(s -> {
            items.consumeHeld(s, original.ticket(), owner, original.stack().operation().toString(),
                    "basket", original.stack().payload());
            var parts = new ArrayList<Held>();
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

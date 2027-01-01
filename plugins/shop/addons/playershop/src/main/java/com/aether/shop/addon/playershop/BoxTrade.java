package com.aether.shop.addon.playershop;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.InventoryPlan;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.session.SessionRegistry;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopStorage;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 扩展只负责核实实物和线程归属，出入账与重启恢复在核心中完成。 */
record BoxTrade(PlayerShopPlugin plugin, BoxStore store, BoxIndex index, ShopStorage.Exchange exchange) {
    CompletableFuture<Boolean> run(Box box, Player actor, boolean buying, int amount, int taxPpm) {
        var sample = ShopItems.decodeSample(box.terms().sample());
        var config = plugin.config();
        if (amount < 1 || amount > config.maxTradeQuantity(sample)) throw new IllegalArgumentException("Bad quantity");
        if (!plugin.mayTrade(actor, box) || box.terms().paused()) return completedFuture(false);
        long unit = buying ? box.terms().buy() : box.terms().sell();
        if (unit == 0 || unit > Long.MAX_VALUE / amount) return completedFuture(false);
        var inventory = index.stock(box, actor.getWorld());
        var plan = InventoryPlan.exact(inventory, sample, buying ? -amount : amount);
        if (plan == null || !buying && InventoryOps.countMatching(actor.getInventory(), ItemMatcher.exact(sample)) < amount) {
            return completedFuture(false);
        }
        var parts = Box.parts(actor.getWorld(), inventory);
        var offer = new ShopStorage.Offer(UUID.randomUUID(), box.id(), box.version(), actor.getUniqueId(), buying,
                box.terms().sample(), box.address().world(), parts[0], parts[1], inventory.getSize(), plan, taxPpm);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.quoteTtlSeconds());
        return exchange.trade(offer, () -> withdraw(box, offer, actor, deadline), () -> move(box, offer, actor, deadline));
    }

    private boolean current(ShopStorage.Offer deal, Player actor, long deadline) {
        var session = plugin.get(SessionRegistry.class).find(deal.player());
        return session != null && session.onlinePlayer() == actor && System.nanoTime() < deadline && plugin.online();
    }

    private CompletableFuture<Boolean> withdraw(Box box, ShopStorage.Offer d, Player actor, long deadline) {
        var scheduler = plugin.scheduler();
        var task = scheduler.supplyOnEntity(actor, () -> {
            if (!current(d, actor, deadline) || !plugin.mayTrade(actor, box)) return false;
            if (d.buying()) return true;
            return InventoryOps.removeExact(actor.getInventory(), ItemMatcher.exact(ShopItems.decodeSample(d.sample())), d.quantity());
        });
        return task.exceptionallyCompose(error -> task.isCancelled()
                ? completedFuture(false) : CompletableFuture.failedFuture(error)).thenCompose(ok -> {
            if (!ok || !d.buying()) return completedFuture(ok);
            return move(box, d, actor, deadline);
        });
    }

    private CompletableFuture<Boolean> move(Box box, ShopStorage.Offer d, Player actor, long deadline) {
        return index.modify(box, d.operation(), inv -> current(d, actor, deadline)
                && d.stock().apply(inv, ShopItems.decodeSample(d.sample())));
    }
}

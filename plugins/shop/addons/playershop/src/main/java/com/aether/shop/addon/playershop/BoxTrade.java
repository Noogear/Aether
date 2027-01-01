package com.aether.shop.addon.playershop;

import com.aether.shop.api.ShopItems;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.InventoryPlan;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.session.SessionRegistry;
import com.aether.shop.api.ShopStorage;
import org.bukkit.entity.Player;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 扩展只负责核实实物和线程归属，出入账与重启恢复在核心中完成。 */
record BoxTrade(PlayerShopPlugin plugin, BoxStore store, BoxIndex index, ShopStorage.Exchange exchange) {
    CompletableFuture<Boolean> run(Box box, Player actor, boolean buying, int amount) {
        var example = ShopItems.decode(box.terms().sample());
        if (amount < 1 || amount > example.getMaxStackSize()) throw new IllegalArgumentException("Bad quantity");
        if (!plugin.mayTrade(actor, box) || box.terms().paused()) return completedFuture(false);
        long unit = buying ? box.terms().buy() : box.terms().sell();
        if (unit == 0 || unit > Long.MAX_VALUE / amount) return completedFuture(false);
        var inventory = index.stock(box, actor.getWorld());
        var plan = InventoryPlan.exact(inventory, example, buying ? -amount : amount);
        if (plan == null || !buying && InventoryOps.countMatching(actor.getInventory(), ItemMatcher.exact(example)) < amount) {
            return completedFuture(false);
        }
        var parts = Box.parts(actor.getWorld(), inventory);
        var offer = new ShopStorage.Offer(java.util.UUID.randomUUID(), box.id(), box.version(), actor.getUniqueId(), buying,
                ShopItems.encode(example.asQuantity(amount)), box.address().world(), parts[0], parts[1], plan);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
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
            var sample = ShopItems.decode(d.goods());
            return InventoryOps.removeExact(actor.getInventory(), ItemMatcher.exact(sample), sample.getAmount());
        });
        return task.exceptionallyCompose(error -> task.isCancelled()
                ? completedFuture(false) : CompletableFuture.failedFuture(error)).thenCompose(ok -> {
            if (!ok || !d.buying()) return completedFuture(ok);
            return move(box, d, actor, deadline);
        });
    }

    private CompletableFuture<Boolean> move(Box box, ShopStorage.Offer d, Player actor, long deadline) {
        return index.modify(box, d.operation(), inv -> current(d, actor, deadline)
                && d.stock().apply(inv, ShopItems.decode(d.goods())));
    }

}

package com.aether.shop.app;

import com.aether.engine.item.InventoryOps;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds.Cue;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 购买发货、收件箱批量领取与箱店成交推送。 */
final class ShopDeliveries {
    private ShopDeliveries() {}

    static void deliverPurchase(ShopMarket market, UUID owner, UUID ticket) {
        var shop = market.plugin.active();
        var player = market.sessions.onlinePlayer(owner);
        if (shop == null || player == null) return;
        market.views.reply(player, give(market, shop, player, ticket).thenApply(done -> {
            market.display.play(player, done ? Cue.SUCCESS : Cue.NOTICE);
            return done ? market.messages.render("box-delivered") : market.inbox("box-mail");
        }));
    }

    static CompletableFuture<Component> collect(ShopMarket market, ShopSettlement shop, Player player,
                                                com.aether.engine.session.SessionKey<Boolean> collecting) {
        var owner = player.getUniqueId();
        var session = market.sessions.require(owner);
        if (session.getAndSet(collecting, true) != null) return completedFuture(market.messages.render("collecting"));
        return shop.journal().items().readyForOwner(owner).thenCompose(rows -> {
            if (rows.isEmpty()) return completedFuture(market.messages.render("none"));
            var count = completedFuture(0);
            for (var row : rows) {
                count = count.thenCompose(n -> give(market, shop, player, row.id()).thenApply(done -> done ? n + 1 : n));
            }
            return count.thenApply(n -> {
                boolean complete = n == rows.size();
                market.display.play(player, complete ? Cue.SUCCESS : Cue.NOTICE);
                return market.inbox(complete ? "collected" : "collect-partial", n, rows.size());
            });
        }).whenComplete((v, error) -> session.remove(collecting));
    }

    static CompletableFuture<Boolean> give(ShopMarket market, ShopSettlement shop, Player player, UUID ticket) {
        return shop.claim(player.getUniqueId(), ticket, payload -> market.inventory(player, () -> {
            if (!market.authorized(player, shop)) return false;
            var bundle = ShopItems.decodeBundle(payload);
            var inv = player.getInventory();
            if (InventoryOps.availableSpace(inv, bundle.sample()) < bundle.quantity()) return false;
            if (InventoryOps.insertAmount(inv, bundle.sample(), bundle.quantity()) != 0) {
                throw new IllegalStateException("Partial delivery " + ticket);
            }
            return true;
        }));
    }
}

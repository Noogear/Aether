package com.aether.shop.app;

import com.aether.engine.item.ItemMatcher;
import com.aether.shop.api.MarketQuote.Side;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.concurrent.CompletableFuture;

/** 快捷指令处理：/worth 实时估价、/sell hand 快捷询价卖出、/sell all 预选全背包出售篮。 */
record ShopQuickCommands(AetherShopPlugin plugin, ShopMarket market) {
    int sellHand(Player player, int requested, boolean max) {
        var shop = plugin.active();
        if (shop == null || !market.authorized(player, shop)) {
            player.sendMessage(market.messages.render(shop == null ? "loading" : "unavailable"));
            return 0;
        }
        var hand = player.getInventory().getItemInMainHand();
        if (hand.isEmpty()) {
            player.sendMessage(market.messages.render("empty-hand"));
            return 0;
        }
        var catalog = market.catalog.get();
        var key = market.matchSellable(player, catalog, hand);
        if (key == null) {
            player.sendMessage(market.messages.render("basket-unmatched"));
            return 0;
        }
        int amount = requested > 0 ? requested : catalog.saleBatch(key, hand.getAmount(), 0);
        if (!max && amount <= 0) {
            player.sendMessage(market.messages.render("basket-incomplete"));
            return 0;
        }
        return market.quote(player, key, Side.SELL, Math.max(1, amount), false, max) ? 1 : 0;
    }

    int sellAll(Player player) {
        var shop = plugin.active();
        if (shop == null || !market.authorized(player, shop)) {
            player.sendMessage(market.messages.render(shop == null ? "loading" : "unavailable"));
            return 0;
        }
        var catalog = market.catalog.get();
        if (!BasketPlanner.hasSellable(market, catalog, player)) {
            player.sendMessage(market.messages.render("basket-no-items"));
            return 0;
        }
        return market.basket(player, true) ? 1 : 0;
    }

    CompletableFuture<Component> worth(ShopSettlement shop, Player player) {
        var hand = player.getInventory().getItemInMainHand().clone();
        if (hand.isEmpty()) return CompletableFuture.completedFuture(market.messages.render("empty-hand"));
        var catalog = market.catalog.get();
        var sellKey = market.matchSellable(player, catalog, hand);
        if (sellKey == null) return CompletableFuture.completedFuture(unmatchedWorth(shop, catalog, player, hand));
        var location = plugin.location(player);
        if (location == null) return CompletableFuture.completedFuture(market.messages.render("loading"));
        int batch = catalog.saleBatch(sellKey, hand.getAmount(), 0);
        if (batch <= 0) {
            return CompletableFuture.completedFuture(worthPartial(shop, catalog, sellKey, hand));
        }
        var query = market.query(player, sellKey, Side.SELL, batch, location);
        return market.pricing(shop, catalog, query).thenCompose(quoter -> plugin.scheduler().supplyOnEntity(player, () -> {
            var preview = market.prepare(player, shop, quoter, location, hand.asOne());
            var total = market.views.checkout.money(shop, preview.order().quote().amounts());
            var unit = shop.journal().index().reference(catalog, sellKey, Side.SELL, shop.ledger().currencies(), market.display.online());
            return unit.isEmpty()
                    ? market.messages.render("worth-hand", hand.effectiveName(), batch, total)
                    : market.messages.render("worth-hand-unit", hand.effectiveName(), batch, total, unit);
        }));
    }

    private Component worthPartial(ShopSettlement shop, ShopCatalog catalog, String key, ItemStack hand) {
        int min = catalog.minimumBatch(key, market.maxTradeQuantity(hand));
        var ref = shop.journal().index().reference(catalog, key, Side.SELL, shop.ledger().currencies(), market.display.online());
        return ref.isEmpty()
                ? market.messages.render("worth-batch-needed", hand.effectiveName(), min)
                : market.messages.render("worth-batch-unit", hand.effectiveName(), min, ref);
    }

    private Component unmatchedWorth(ShopSettlement shop, ShopCatalog catalog, Player player, ItemStack hand) {
        String id = market.identify(hand);
        String key = catalog.sellByItem().get(id);
        if (key != null) {
            var product = catalog.products().get(key);
            if (product.visible(System.currentTimeMillis()) && ItemMatcher.exact(market.build(product, player)).matches(hand)) {
                var buy = shop.journal().index().reference(catalog, key, Side.BUY, shop.ledger().currencies(), market.display.online());
                if (!buy.isEmpty()) return market.messages.render("worth-buy-only", hand.effectiveName(), buy);
            }
        }
        return market.messages.render("basket-unmatched");
    }
}

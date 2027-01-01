package com.aether.shop.app;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemMatcher;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopItems;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.app.ShopMarket.Preview;
import org.bukkit.entity.Player;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** 并发池版本递增导致陈旧时，复用已确认倍率重算；仅当总价、税额与资金模式完全不变时透明重试，并返回实际落库的 Order。 */
final class QuoteRetry {
    record Outcome(ShopIntent intent, Order order) {}

    private QuoteRetry() {}

    static CompletableFuture<Outcome> execute(ShopMarket market, ShopSettlement shop, Player player, Preview confirmed) {
        int limit = market.display.options().trading().maxQuoteRetries();
        return attempt(market, shop, player, confirmed, confirmed, 0, limit);
    }

    private static CompletableFuture<Outcome> attempt(ShopMarket market, ShopSettlement shop, Player player,
                                                      Preview confirmed, Preview current, int retry, int limit) {
        var order = current.order();
        return shop.trade(order, null, () -> market.inventory(player, () -> admit(market, shop, player, current)))
                .thenApply(intent -> new Outcome(intent, order))
                .exceptionallyCompose(error -> {
                    if (retry >= limit || !(unwrap(error) instanceof StaleOffer)) {
                        return CompletableFuture.failedFuture(error);
                    }
                    return refresh(market, shop, player, confirmed)
                            .thenCompose(next -> attempt(market, shop, player, confirmed, next, retry + 1, limit));
                });
    }

    private static boolean admit(ShopMarket market, ShopSettlement shop, Player player, Preview pending) {
        if (!market.eligible(shop, player, pending)) return false;
        var order = pending.order();
        if (order.quote().side() == Side.BUY) return true;
        var sample = ShopItems.decodeSample(order.sample());
        return InventoryOps.removeExact(player.getInventory(), ItemMatcher.exact(sample), order.quote().quantity());
    }

    private static CompletableFuture<Preview> refresh(ShopMarket market, ShopSettlement shop, Player player, Preview confirmed) {
        var q = confirmed.order().quote();
        var catalog = market.catalog.get();
        if (!catalog.epoch().equals(q.catalogEpoch())) {
            return CompletableFuture.failedFuture(new StaleOffer(q.product()));
        }
        var query = market.query(player, q.product(), q.side(), q.quantity(), confirmed.location());
        return market.pricing(shop, catalog, query).thenCompose(quoter -> market.plugin.scheduler().supplyOnEntity(player, () -> {
            if (!market.eligible(shop, player, confirmed)) throw new StaleOffer(q.product());
            var sample = ShopItems.decodeSample(confirmed.order().sample());
            var next = market.reprice(player, shop, quoter, confirmed.location(), sample, confirmed.factorBps());
            if (!sameTerms(confirmed, next)) throw new StaleOffer(q.product());
            return new Preview(next.order(), next.plan(), next.location(), next.itemEpoch(), confirmed.created(),
                    next.taxes(), next.factorBps());
        }));
    }

    private static boolean sameTerms(Preview expected, Preview actual) {
        var a = expected.order().quote();
        var b = actual.order().quote();
        return a.amounts().equals(b.amounts()) && a.funding() == b.funding() && expected.taxes().equals(actual.taxes());
    }

    private static Throwable unwrap(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        return error;
    }
}

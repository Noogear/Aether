package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.engine.text.CompiledNamespace;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.MarketResources.Stock;
import com.aether.shop.domain.PoolMetricsRing;
import com.aether.shop.domain.PricingCurve;
import com.aether.shop.domain.TradePrice;

import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** 只读展示按池保存最新版本。引用同一池的所有商品直接读取该版本，避免逐个修补旧价格。 */
final class WorthIndex {
    record Change(Stock stock, long quantity, long settledAt) {}

    private final ConcurrentHashMap<String, Stock> stocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PoolMetricsRing> metrics = new ConcurrentHashMap<>();

    void hydrate(DatabasePool db) {
        long since = System.currentTimeMillis() - 25 * 3_600_000L;
        stocks.clear();
        metrics.clear();
        db.readSnapshot(s -> {
            s.forEachRow("SELECT pool_id,available,held,revision,bought,sold,price_offset,price_ms FROM shop_stock",
                    SqlSession.ParamBinder.NONE, r -> stocks.put(r.getString(1), new Stock(r.getString(1), r.getLong(2),
                            r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getDouble(7), r.getLong(8))));
            s.forEachRow("""
                    SELECT m.pool_id,t.kind,m.units,t.settled_ms FROM shop_tx_intents t
                    JOIN shop_moves m ON t.op_id=m.op_id WHERE t.settled_ms>=?
                    """, p -> p.setLong(1, since), r -> ring(r.getString(1)).add(r.getLong(4), "BUY".equals(r.getString(2)), r.getLong(3)));
            return null;
        });
    }

    static List<Change> changes(SqlSession s, UUID operation) {
        return s.queryList("""
                SELECT m.pool_id,s.available,s.held,s.revision,s.bought,s.sold,s.price_offset,s.price_ms,m.units,COALESCE(t.settled_ms,0)
                FROM shop_moves m JOIN shop_stock s ON s.pool_id=m.pool_id JOIN shop_tx_intents t ON t.op_id=m.op_id WHERE m.op_id=?
                """, p -> p.setString(1, operation.toString()), r -> new Change(new Stock(r.getString(1), r.getLong(2),
                r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getDouble(7), r.getLong(8)), r.getLong(9), r.getLong(10)));
    }

    void publish(List<Change> changes, boolean settled, boolean buy) {
        for (var change : changes) {
            var next = change.stock();
            stocks.merge(next.pool(), next, (old, update) -> update.revision() > old.revision() ? update : old);
            if (settled) ring(next.pool()).add(change.settledAt(), buy, change.quantity());
        }
    }

    private PoolMetricsRing ring(String key) { return metrics.computeIfAbsent(key, _ -> new PoolMetricsRing()); }

    private Stock stock(ShopCatalog.Source source) {
        var current = stocks.get(source.pool());
        return current == null ? new Stock(source.pool(), source.initial(), 0, 0, 0, 0) : current;
    }

    long available(ShopCatalog.Source source) {
        return Math.max(0L, stock(source).available() - source.model().curve().minimum());
    }

    String volume(ShopCatalog catalog, String key, boolean buy) {
        var product = catalog.products().get(key);
        if (product == null || product.source() == null) return "";
        var values = metrics.get(product.source().pool());
        return values == null ? "0" : Long.toString(Math.round(values.volume(System.currentTimeMillis(), buy)));
    }

    CompiledNamespace namespace(Supplier<ShopCatalog> catalog, CurrencyRegistry registry, java.util.function.IntSupplier online) {
        return CompiledNamespace.builder("aethershop").exact("products", _ -> Integer.toString(catalog.get().keys().size()))
                .prefix("stock_", (_, key) -> {
                    var product = catalog.get().products().get(key);
                    return product == null || product.source() == null ? "" : Long.toString(stock(product.source()).available());
                })
                .prefix("buy24h_", (_, key) -> volume(catalog.get(), key, true))
                .prefix("sell24h_", (_, key) -> volume(catalog.get(), key, false))
                .prefix("buy_", (_, key) -> reference(catalog.get(), key, Side.BUY, registry, online.getAsInt()))
                .prefix("sell_", (_, key) -> reference(catalog.get(), key, Side.SELL, registry, online.getAsInt()))
                .build();
    }

    /** 直连池公开基准价不含个人额度、事件或金库分配，不能作为成交依据。 */
    String reference(ShopCatalog catalog, String key, Side side, CurrencyRegistry registry, int online) {
        var product = catalog.products().get(key);
        if (product == null || product.source() == null) return "";
        var source = product.source();
        long now = System.currentTimeMillis();
        if (!product.publicPrice(side == Side.BUY, now)) return "";
        var pool = stock(source);
        boolean buy = side == Side.BUY;
        if (buy ? pool.available() <= source.model().curve().minimum() : pool.available() == Long.MAX_VALUE) return "";
        var frame = new PricingCurve.Frame(source.model().median(), now, online, -1,
                0, 0, pool.bought(), pool.sold());
        var text = new StringJoiner(" + ");
        for (var price : (buy ? source.buy() : source.sell()).entrySet()) {
            var coin = registry.find(price.getKey());
            if (coin == null) return "";
            long base = source.model().price(price.getValue(), coin.scale(), pool.available(), 1, buy, frame, pool.pricingOffset(source, now));
            if (base == 0) return "";
            var amount = TradePrice.calculate(base, 10_000, product.taxPpm(), buy);
            text.add(coin.format(amount.net()) + " " + coin.id().code());
        }
        return text.toString();
    }
}

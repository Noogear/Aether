package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.math.MoneyMath128;
import com.aether.engine.text.CompiledNamespace;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.MarketResources.Stock;
import com.aether.shop.domain.Flat;
import com.aether.shop.domain.PoolMetricsRing;
import com.aether.shop.domain.PricingCurve;
import com.aether.shop.domain.TradePrice;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** 只读展示按池保存最新版本。引用同一池的所有商品直接读取该版本，避免逐个修补旧价格。 */
final class WorthIndex {
    record Change(Stock stock, long quantity, long settledAt) {}
    record Estimate(Map<CurrencyId, Long> totals, boolean partial) {}

    private static final char[] BARS = {'▁', '▂', '▃', '▄', '▅', '▆', '▇', '█'};
    private static final int SPARKLINE_COLUMNS = 12;
    private static final String EMPTY_SPARKLINE = "<dark_gray>" + String.valueOf(BARS[0]).repeat(SPARKLINE_COLUMNS);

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
        return current == null ? Stock.initial(source.pool(), source.initial()) : current;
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

    /** 将领域层的 24h 分桶数据渲染为 MiniMessage 走势条（零空闲分配）。 */
    String sparkline(ShopCatalog catalog, String key) {
        var product = catalog.products().get(key);
        if (product == null || product.source() == null) return "";
        var values = metrics.get(product.source().pool());
        if (values == null) return EMPTY_SPARKLINE;
        return renderSparkline(values.buckets(System.currentTimeMillis(), SPARKLINE_COLUMNS, BARS.length));
    }

    static String renderSparkline(List<PoolMetricsRing.Bucket> buckets) {
        var sb = new StringBuilder(buckets.size() * 14);
        String activeColor = null;
        for (var bucket : buckets) {
            long total = bucket.total();
            String color = total == 0 ? "<dark_gray>" : bucket.bought() >= bucket.sold() ? "<aqua>" : "<gold>";
            if (!color.equals(activeColor)) {
                sb.append(color);
                activeColor = color;
            }
            sb.append(BARS[bucket.level()]);
        }
        return sb.toString();
    }

    int priceRatioPercent(ShopCatalog catalog, String key, int online) {
        var product = catalog.products().get(key);
        if (product == null || product.source() == null) return -1;
        var source = product.source();
        if (source.model().curve() == Flat.INSTANCE) return -1;
        long now = System.currentTimeMillis();
        if (!product.publicPrice(true, now)) return -1;
        var pool = stock(source);
        double virtual = Math.max(source.model().curve().minimum(), pool.available() + pool.pricingOffset(source, now));
        var frame = frame(source, pool, now, online);
        return (int) Math.round(source.model().curve().factor(virtual, frame) * 100.0);
    }

    /** 基于只读内存库存估算出售篮总额，不查库不扣库存，仅作玩家确认前参考。 */
    Estimate estimateSell(ShopCatalog catalog, Object2IntMap<String> counts, CurrencyRegistry registry, int online) {
        var totals = new Object2LongLinkedOpenHashMap<CurrencyId>();
        var virtual = new Object2LongOpenHashMap<String>();
        virtual.defaultReturnValue(-1L);
        boolean partial = false;
        long now = System.currentTimeMillis();
        for (var entry : counts.object2IntEntrySet()) {
            if (!estimateProduct(catalog, entry.getKey(), entry.getIntValue(), registry, online, now, virtual, totals)) {
                partial = true;
            }
        }
        return new Estimate(Object2LongMaps.unmodifiable(totals), partial);
    }

    private boolean estimateProduct(ShopCatalog catalog, String key, int qty, CurrencyRegistry registry, int online,
                                    long now, Object2LongOpenHashMap<String> virtual, Object2LongLinkedOpenHashMap<CurrencyId> totals) {
        var product = catalog.products().get(key);
        if (product == null || product.source() == null || !product.publicPrice(false, now)) return false;
        var source = product.source();
        var pool = stock(source);
        long current = virtual.getLong(source.pool());
        if (current < 0) current = pool.available();
        if (Long.MAX_VALUE - current < qty) return false;
        var frame = frame(source, pool, now, online);
        double offset = pool.pricingOffset(source, now);
        for (var price : source.sell().entrySet()) {
            var coin = registry.find(price.getKey());
            if (coin == null) return false;
            long net = netPrice(source, product.taxPpm(), price.getValue(), coin.scale(), current, qty, false, frame, offset);
            if (net > 0) totals.put(coin.id(), MoneyMath128.saturatingAdd(totals.getLong(coin.id()), net));
        }
        virtual.put(source.pool(), current + qty);
        return true;
    }

    CompiledNamespace namespace(Supplier<ShopCatalog> catalog, CurrencyRegistry registry, IntSupplier online) {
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
        boolean buy = side == Side.BUY;
        if (!product.publicPrice(buy, now)) return "";
        var pool = stock(source);
        if (buy ? pool.available() <= source.model().curve().minimum() : pool.available() == Long.MAX_VALUE) return "";
        var frame = frame(source, pool, now, online);
        double offset = pool.pricingOffset(source, now);
        var text = new StringJoiner(" + ");
        for (var price : (buy ? source.buy() : source.sell()).entrySet()) {
            var coin = registry.find(price.getKey());
            if (coin == null) return "";
            long net = netPrice(source, product.taxPpm(), price.getValue(), coin.scale(), pool.available(), 1, buy, frame, offset);
            if (net == 0) return "";
            text.add(coin.format(net) + " " + coin.id().code());
        }
        return text.toString();
    }

    private static PricingCurve.Frame frame(ShopCatalog.Source source, Stock pool, long now, int online) {
        return new PricingCurve.Frame(source.model().median(), now, online, -1, 0, 0, pool.bought(), pool.sold());
    }

    private static long netPrice(ShopCatalog.Source source, int taxPpm, long unit, int scale, long stock, int qty,
                                 boolean buy, PricingCurve.Frame frame, double offset) {
        long base = source.model().price(unit, scale, stock, qty, buy, frame, offset);
        return base == 0 ? 0 : TradePrice.calculate(base, MoneyMath128.BPS_ONE, taxPpm, buy).net();
    }
}

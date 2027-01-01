package com.aether.shop.app;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.app.ShopIntent.Order;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 库存、可退空间和个人额度随意图一起提交。恢复只读取已登记的原料明细和原窗口。 */
record MarketResources(List<Move> moves, List<Stock> observations, List<Limit> limits, long expires) {
    record Stock(String pool, long available, long held, long revision, long bought, long sold, double offset, long sampled) {
        Stock(String pool, long available, long held, long revision, long bought, long sold) {
            this(pool, available, held, revision, bought, sold, 0, 0);
        }

        double pricingOffset(ShopCatalog.Source source, long now) {
            return source.model().offset(available, offset, sampled, now);
        }
    }

    record Move(Stock stock, long units, double offset, long sampled) {
        Move {
            if (units <= 0) throw new IllegalArgumentException("Invalid stock movement");
        }
    }
    record Usage(String key, long count, long gross) {}
    record Limit(Usage observed, @Nullable Usage opposite, long maximum, long gross) {
        void check(int count) {
            if (count > maximum - observed.count()) throw new StaleOffer(observed.key());
        }
    }

    MarketResources {
        moves = List.copyOf(moves);
        observations = List.copyOf(observations);
        limits = List.copyOf(limits);
        if (moves.isEmpty()) throw new IllegalArgumentException("No inventory allocation");
    }

    List<String> keys() {
        var result = new ArrayList<String>();
        for (var move : moves) result.add("pool:" + move.stock().pool());
        for (var stock : observations) result.add("pool:" + stock.pool());
        for (var limit : limits) {
            result.add("quota:" + limit.observed().key());
            if (limit.opposite() != null) result.add("quota:" + limit.opposite().key());
        }
        return result;
    }

    static SchemaMigration schema() {
        return new SchemaMigration(2, "Versioned inventory allocations and rotation counters", List.of(
                "CREATE INDEX shop_pool_history ON shop_tx_intents(pool_id,kind)",
                "ALTER TABLE shop_stock ADD COLUMN bought INTEGER NOT NULL DEFAULT 0 CHECK(typeof(bought)='integer' AND bought>=0)",
                "ALTER TABLE shop_stock ADD COLUMN sold INTEGER NOT NULL DEFAULT 0 CHECK(typeof(sold)='integer' AND sold>=0)",
                "ALTER TABLE shop_stock ADD COLUMN revision INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE shop_stock ADD COLUMN held INTEGER NOT NULL DEFAULT 0 CHECK(typeof(held)='integer' AND held>=0)",
                "ALTER TABLE shop_tx_intents ADD COLUMN settled_ms INTEGER",
                "UPDATE shop_tx_intents SET settled_ms=updated_ms WHERE state IN ('SETTLED','REFUNDING')",
                "CREATE INDEX shop_recent ON shop_tx_intents(settled_ms)",
                "ALTER TABLE shop_tx_intents ADD COLUMN plan_id TEXT",
                """
                CREATE TABLE shop_moves (op_id TEXT NOT NULL REFERENCES shop_tx_intents(op_id),
                  pool_id TEXT NOT NULL REFERENCES shop_stock(pool_id), units INTEGER NOT NULL CHECK(units>0),
                  PRIMARY KEY(op_id,pool_id))
                """,
                """
                CREATE TABLE shop_quota (quota_key TEXT PRIMARY KEY,
                  used INTEGER NOT NULL CHECK(used>=0 AND typeof(used)='integer'),
                  gross INTEGER NOT NULL CHECK(gross>=0 AND typeof(gross)='integer'))
                """,
                """
                CREATE TABLE shop_quota_moves (op_id TEXT NOT NULL REFERENCES shop_tx_intents(op_id),
                  quota_key TEXT NOT NULL REFERENCES shop_quota(quota_key),
                  gross INTEGER NOT NULL, PRIMARY KEY(op_id,quota_key))
                """,
                "CREATE INDEX shop_quota_progress ON shop_quota_moves(quota_key,op_id)",
                """
                INSERT INTO shop_moves SELECT op_id,pool_id,quantity FROM shop_tx_intents
                """,
                """
                UPDATE shop_stock SET bought=(SELECT COALESCE(SUM(quantity),0) FROM shop_tx_intents
                  WHERE pool_id=shop_stock.pool_id AND kind='BUY' AND state NOT IN ('ROLLED_BACK','FROZEN')),
                  sold=(SELECT COALESCE(SUM(quantity),0) FROM shop_tx_intents
                  WHERE pool_id=shop_stock.pool_id AND kind='SELL' AND state NOT IN ('ROLLED_BACK','FROZEN')),
                  held=(SELECT COALESCE(SUM(t.quantity),0) FROM shop_tx_intents t
                  LEFT JOIN shop_items i ON t.delivery_ticket_id=i.op_id WHERE t.pool_id=shop_stock.pool_id
                  AND (t.state IN ('INIT','TAKING_ITEM','HELD','PAYING','PENDING_RECONCILE','REFUNDING')
                  OR (t.kind='BUY' AND t.state='SETTLED' AND i.state IN ('READY','GIVING','FROZEN'))))
                """));
    }

    static Stock read(SqlSession s, String key, long initial) {
        var row = s.queryOne("SELECT available,held,revision,bought,sold,price_offset,price_ms FROM shop_stock WHERE pool_id=?",
                p -> p.setString(1, key), r -> new Stock(key, r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getDouble(6), r.getLong(7)));
        return row == null ? new Stock(key, initial, 0, 0, 0, 0) : row;
    }

    static Usage usage(SqlSession s, String key) {
        var row = s.queryOne("SELECT used,gross FROM shop_quota WHERE quota_key=?",
                p -> p.setString(1, key), r -> new Usage(key, r.getLong(1), r.getLong(2)));
        return row == null ? new Usage(key, 0, 0) : row;
    }

    void reserve(SqlSession s, Order order) {
        if (System.currentTimeMillis() >= expires) throw new StaleOffer("rotation");
        var q = order.quote();
        for (var observed : observations) {
            if (!read(s, observed.pool(), observed.available()).equals(observed)) throw new StaleOffer(observed.pool());
        }
        for (var move : moves) allocate(s, q, move);
        for (var limit : limits) takeLimit(s, q, limit);
    }

    private static void allocate(SqlSession s, MarketQuote q, Move move) {
        Stock stock = move.stock();
        long units = move.units();
        boolean buy = q.side() == MarketQuote.Side.BUY;
        if (buy ? units > stock.available() : units > Long.MAX_VALUE - stock.available() - stock.held()) {
            throw new StaleOffer(stock.pool());
        }
        Math.addExact(buy ? stock.bought() : stock.sold(), units);
        s.update("INSERT INTO shop_stock(pool_id,available) VALUES (?,?) ON CONFLICT(pool_id) DO NOTHING",
                p -> p.setString(1, stock.pool()).setLong(2, stock.available()));
        int updated = s.update("""
                UPDATE shop_stock SET available=available-?,held=held+?,revision=revision+1,bought=bought+?,sold=sold+?,
                  price_offset=?,price_ms=? WHERE pool_id=? AND revision=? AND available=? AND held=?
                """, p -> p.setLong(1, buy ? units : 0).setLong(2, units).setLong(3, buy ? units : 0)
                .setLong(4, buy ? 0 : units).setDouble(5, move.offset()).setLong(6, move.sampled())
                .setString(7, stock.pool()).setLong(8, stock.revision()).setLong(9, stock.available()).setLong(10, stock.held()));
        if (updated != 1) throw new StaleOffer(stock.pool());
        s.update("INSERT INTO shop_moves VALUES (?,?,?)", p -> p.setString(1, q.operation().toString())
                .setString(2, stock.pool()).setLong(3, units));
    }

    private static void takeLimit(SqlSession s, MarketQuote quote, Limit limit) {
        reserveLimit(s, quote, limit);
        s.update("INSERT INTO shop_quota_moves VALUES (?,?,?)", p -> p.setString(1, quote.operation().toString())
                .setString(2, limit.observed().key()).setLong(3, limit.gross()));
    }

    void reserveMatch(SqlSession s, MarketQuote q) {
        if (System.currentTimeMillis() >= expires) throw new StaleOffer("rotation");
        for (var move : moves) {
            var stock = move.stock();
            if (!stock.equals(read(s, stock.pool(), stock.available()))) throw new StaleOffer(stock.pool());
        }
        for (var stock : observations) {
            if (!stock.equals(read(s, stock.pool(), stock.available()))) throw new StaleOffer(stock.pool());
        }
        var personal = limits.getFirst();
        reserveLimit(s, q, personal);
        s.update("INSERT INTO shop_auto_sales VALUES (?,?,?,?)", p -> p.setString(1, q.operation().toString())
                .setString(2, personal.observed().key()).setInt(3, q.quantity()).setLong(4, personal.gross()));
    }

    private static void reserveLimit(SqlSession s, MarketQuote quote, Limit limit) {
        var before = limit.observed();
        var opposite = limit.opposite();
        if (opposite != null && !opposite.equals(usage(s, opposite.key()))) throw new StaleOffer(opposite.key());
        limit.check(quote.quantity());
        long gross = Math.addExact(before.gross(), limit.gross());
        s.update("INSERT INTO shop_quota VALUES (?,0,0) ON CONFLICT(quota_key) DO NOTHING",
                p -> p.setString(1, before.key()));
        int changed = s.update("""
                UPDATE shop_quota SET used=used+?,gross=? WHERE quota_key=? AND used=? AND gross=?
                """, p -> p.setInt(1, quote.quantity()).setLong(2, gross).setString(3, before.key())
                .setLong(4, before.count()).setLong(5, before.gross()));
        if (changed != 1) throw new StaleOffer(before.key());
    }

    /** 买单到实际领取才释放可退库存空间，卖单在入账前已经预留全部入库空间。 */
    static void finish(SqlSession s, ShopIntent intent, boolean paid) {
        if (!paid) {
            releaseLimit(s, intent.op());
            s.update("""
                    UPDATE shop_stock AS stock SET bought=bought-?*m.units,sold=sold-?*m.units
                    FROM shop_moves AS m WHERE m.op_id=? AND m.pool_id=stock.pool_id
                    """, p -> p.setInt(1, intent.buying() ? 1 : 0).setInt(2, intent.buying() ? 0 : 1)
                    .setString(3, intent.op().toString()));
        }
        if (!paid || !intent.buying()) release(s, intent.op().toString(), paid != intent.buying());
    }

    static void delivered(SqlSession s, UUID ticket) {
        var id = s.queryOne("SELECT op_id FROM shop_tx_intents WHERE delivery_ticket_id=? AND kind='BUY' AND state='SETTLED'",
                p -> p.setString(1, ticket.toString()), r -> r.getString(1));
        if (id != null) release(s, id, false);
    }

    private static void release(SqlSession s, String id, boolean restock) {
        int changed = s.update("""
                UPDATE shop_stock AS stock SET available=available+?*m.units,held=held-m.units,revision=revision+1
                FROM shop_moves AS m WHERE m.op_id=? AND m.pool_id=stock.pool_id
                """, p -> p.setInt(1, restock ? 1 : 0).setString(2, id));
        if (changed == 0) throw new IllegalStateException("Missing stock allocation " + id);
    }

    /** 预留占用额度，只有本地成交才计入完成量。窗口切换不会重写旧账。 */
    static long filled(SqlSession s, String key) {
        return s.queryOne("""
                SELECT COALESCE(SUM(t.quantity),0) FROM shop_quota_moves m
                JOIN shop_tx_intents t ON t.op_id=m.op_id WHERE m.quota_key=? AND t.state='SETTLED'
                """, p -> p.setString(1, key), r -> r.getLong(1));
    }

    private static void releaseLimit(SqlSession s, UUID id) {
        s.update("""
                UPDATE shop_quota AS q SET used=used-t.quantity,gross=q.gross-m.gross
                FROM shop_tx_intents AS t JOIN shop_quota_moves AS m ON t.op_id=m.op_id
                WHERE t.op_id=? AND m.quota_key=q.quota_key
                """, p -> p.setString(1, id.toString()));
    }
}

package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.TradeBoard;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.api.TradeBoard.Position;
import com.aether.shop.api.TradeBoard.Terms;
import com.aether.shop.app.BasketSettlement.Held;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 活跃簿与结算意图共用数据库快照。出价、退前标和发货在一次版本切换中生效。 */
record OrderJournal(DatabasePool pool, ItemTransferLedger items) {
    record Step(UUID op, Listing order, Position next, @Nullable UUID receiver, @Nullable UUID supplier,
                @Nullable Held goods, boolean creating) {}

    private static final String SELECT = """
            SELECT id,market,owner,sample,coin,price,buyout,quantity,tax,version,expires,remaining,reserved,bidder,keywords
            FROM shop_orders
            """;
    private static final String OPEN = " WHERE status='OPEN'";
    // SQLite 在没有分布统计时偏向过期时间和 pending 唯一索引，导致每页都重新排序。
    private static final String BROWSE = SELECT + " INDEXED BY shop_order_recent" + OPEN;
    private static final String OWN = SELECT + " INDEXED BY shop_owner_cap" + OPEN;
    private static final String MATCH = SELECT + " INDEXED BY shop_match" + OPEN;

    static List<String> ddl() {
        return List.of("""
                CREATE TABLE shop_orders (
                  id TEXT PRIMARY KEY, market TEXT NOT NULL, owner TEXT NOT NULL, sample TEXT NOT NULL,
                  coin TEXT NOT NULL, price INTEGER NOT NULL, buyout INTEGER NOT NULL, quantity INTEGER NOT NULL,
                  tax INTEGER NOT NULL, version INTEGER NOT NULL, expires INTEGER NOT NULL, remaining INTEGER NOT NULL,
                  reserved INTEGER NOT NULL CHECK(reserved >= 0), bidder TEXT, status TEXT NOT NULL, pending TEXT UNIQUE,
                  created INTEGER NOT NULL, retry_ms INTEGER NOT NULL DEFAULT 0, keywords TEXT NOT NULL DEFAULT '')
                """,
                "CREATE TABLE shop_auto_sales(op TEXT PRIMARY KEY, quota_key TEXT NOT NULL, quantity INTEGER NOT NULL, gross INTEGER NOT NULL)",
                "CREATE INDEX shop_order_recent ON shop_orders(market, status, created)",
                "CREATE INDEX shop_match ON shop_orders(market, status, sample, coin, price DESC, created) WHERE pending IS NULL",
                "CREATE INDEX shop_owner_cap ON shop_orders(market, owner, status, created)",
                "CREATE INDEX shop_expiry ON shop_orders(market, status, max(expires, retry_ms)) WHERE pending IS NULL",
                """
                CREATE TABLE shop_order_steps (
                  op TEXT PRIMARY KEY, id TEXT NOT NULL REFERENCES shop_orders(id), version INTEGER NOT NULL,
                  expires INTEGER NOT NULL, remaining INTEGER NOT NULL, reserved INTEGER NOT NULL, bidder TEXT,
                  receiver TEXT, supplier TEXT, payload TEXT NOT NULL, ticket TEXT UNIQUE, state TEXT NOT NULL)
                """,
                "CREATE INDEX shop_step_order ON shop_order_steps(id)");
    }

    static CompletableFuture<Void> validate(DatabasePool pool, TradeBoard rules, CurrencyRegistry currencies) {
        return pool.readAsync(s -> {
            s.forEachRow(SELECT + " WHERE market=? AND status IN ('OPEN','NEW')",
                    p -> p.setString(1, rules.account().key()), row -> {
                        var terms = listing(row).terms();
                        currencies.require(terms.currency());
                        rules.validate(terms);
                    });
            return null;
        });
    }

    private static @Nullable UUID uuid(@Nullable String string) {
        return string == null ? null : UUID.fromString(string);
    }

    private static Listing listing(SqlRow r) {
        var terms = new Terms(r.getString(4), r.getString(15), CurrencyId.of(r.getString(5)), r.getLong(6), r.getLong(7),
                r.getInt(8), r.getInt(9));
        var position = new Position(r.getLong(10), r.getLong(11), r.getInt(12), r.getLong(13), uuid(r.nullableString(14)));
        return new Listing(UUID.fromString(r.getString(1)), Account.fromKey(r.getString(2)),
                UUID.fromString(r.getString(3)), terms, position);
    }

    CompletableFuture<Listing> get(Account account, UUID id) {
        return pool.readAsync(s -> {
            var row = s.queryOne(SELECT + OPEN + " AND market=? AND id=? AND pending IS NULL",
                    p -> p.setString(1, account.key()).setString(2, id.toString()), OrderJournal::listing);
            if (row == null) throw new StaleOffer(id.toString());
            return row;
        });
    }

    CompletableFuture<DatabasePool.Page<Listing>> page(Account market, @Nullable UUID mine, ShopSearch.Query query,
                                                        int offset, int limit) {
        long now = System.currentTimeMillis();
        String select = (mine == null ? BROWSE : OWN) + " AND market=? AND expires>? AND pending IS NULL"
                + (mine == null ? "" : " AND owner=?") + query.filter(true);
        return pool.readPage(select, "created DESC,rowid DESC", offset, limit, p -> {
            p.setString(1, market.key()).setLong(2, now);
            int next = 3;
            if (mine != null) p.setString(next++, mine.toString());
            return query.bind(p, next, true);
        }, OrderJournal::listing);
    }

    CompletableFuture<List<Listing>> expired(Account market) {
        return pool.readAsync(s -> s.queryList(
                SELECT + OPEN + " AND market=? AND max(expires,retry_ms)<=? AND pending IS NULL ORDER BY max(expires,retry_ms),rowid LIMIT 64",
                p -> p.setString(1, market.key()).setLong(2, System.currentTimeMillis()), OrderJournal::listing));
    }

    CompletableFuture<Void> defer(Listing row, int backoffMinutes) {
        return pool.writeVoidAsync(s -> s.update("""
                UPDATE shop_orders SET retry_ms=? WHERE id=? AND version=? AND pending IS NULL AND status='OPEN'
                """, p -> p.setLong(1, System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(backoffMinutes))
                .setString(2, row.id().toString()).setLong(3, row.position().version())));
    }

    CompletableFuture<@Nullable Listing> best(UUID actor, String sample, CurrencyId coin) {
        return pool.readAsync(s -> s.queryOne(MATCH + """
                 AND market='escrow_buyorder' AND pending IS NULL AND sample=? AND coin=? AND owner<>? AND expires>?
                 ORDER BY price DESC,created,rowid LIMIT 1
                """, p -> p.setString(1, sample).setString(2, coin.code()).setString(3, actor.toString())
                .setLong(4, System.currentTimeMillis()), OrderJournal::listing));
    }

    private static void create(SqlSession s, Listing order, int cap) {
        var t = order.terms();
        var active = s.queryOne("SELECT COUNT(*) FROM shop_orders WHERE market=? AND owner=? AND status IN ('NEW','OPEN')",
                p -> p.setString(1, order.account().key()).setString(2, order.owner().toString()), r -> r.getInt(1));
        if (Objects.requireNonNull(active) >= cap) throw new StaleOffer("order limit");
        s.update("""
                INSERT INTO shop_orders(id,market,owner,sample,coin,price,buyout,quantity,tax,version,expires,remaining,
                  reserved,bidder,status,pending,created,retry_ms,keywords)
                VALUES(?,?,?,?,?,?,?,?,?,0,?,?,0,NULL,'NEW',NULL,?,0,?)
                """, p -> p.setString(1, order.id().toString()).setString(2, order.account().key())
                .setString(3, order.owner().toString()).setString(4, t.sample()).setString(5, t.currency().code())
                .setLong(6, t.price()).setLong(7, t.buyout()).setInt(8, t.quantity()).setInt(9, t.taxPpm())
                .setLong(10, order.position().expires()).setInt(11, t.quantity()).setLong(12, System.currentTimeMillis())
                .setString(13, t.keywords()));
    }

    void stage(SqlSession s, Step step, int cap) {
        var order = step.order();
        if (step.creating()) create(s, order, cap);
        String op = step.op().toString();
        var next = step.next();
        int changed = s.update("""
                UPDATE shop_orders SET pending=? WHERE id=? AND version=? AND pending IS NULL AND status=?
                """, p -> p.setString(1, op).setString(2, order.id().toString())
                .setLong(3, order.position().version()).setString(4, step.creating() ? "NEW" : "OPEN"));
        if (changed != 1) throw new StaleOffer(order.id().toString());
        String payload;
        if (step.goods() != null) {
            var held = step.goods();
            payload = held.stack().payload();
            items.consumeHeld(s, held.ticket(), Objects.requireNonNull(step.supplier()),
                    held.stack().operation().toString(), "basket", payload);
        } else {
            payload = ShopItems.encodeBundle(order.terms().sample(), order.terms().quantity());
        }
        String item = payload;
        s.update("""
                INSERT INTO shop_order_steps(op,id,version,expires,remaining,reserved,bidder,receiver,supplier,payload,ticket,state)
                VALUES(?,?,?,?,?,?,?,?,?,?,NULL,'PENDING')
                """, p -> p.setString(1, op).setString(2, order.id().toString()).setLong(3, next.version())
                .setLong(4, next.expires()).setInt(5, next.remaining()).setLong(6, next.reserved())
                .setString(7, Objects.toString(next.bidder(), null)).setString(8, Objects.toString(step.receiver(), null))
                .setString(9, Objects.toString(step.supplier(), null)).setString(10, item));
    }

    private record Outcome(String order, Position next, @Nullable UUID owner, String payload) {}

    static void finish(SqlSession s, ItemTransferLedger items, UUID id, boolean paid) {
        String op = id.toString();
        var outcome = s.queryOne("""
                SELECT id,version,expires,remaining,reserved,bidder,receiver,supplier,payload
                FROM shop_order_steps WHERE op=? AND state='PENDING'
                """, p -> p.setString(1, op), r -> new Outcome(r.getString(1), new Position(r.getLong(2),
                r.getLong(3), r.getInt(4), r.getLong(5), uuid(r.nullableString(6))),
                uuid(r.nullableString(paid ? 7 : 8)), r.getString(9)));
        if (outcome == null) return;
        var next = outcome.next();
        int changed;
        if (paid) {
            changed = s.update("""
                    UPDATE shop_orders SET version=?,expires=?,remaining=?,reserved=?,bidder=?,status=?,pending=NULL
                    WHERE id=? AND pending=?
                    """, p -> p.setLong(1, next.version()).setLong(2, next.expires()).setInt(3, next.remaining())
                    .setLong(4, next.reserved()).setString(5, Objects.toString(next.bidder(), null))
                    .setString(6, next.remaining() == 0 ? "CLOSED" : "OPEN").setString(7, outcome.order()).setString(8, op));
        } else {
            s.update("""
                    UPDATE shop_quota AS q SET used=used-a.quantity,gross=q.gross-a.gross
                    FROM shop_auto_sales a WHERE a.op=? AND a.quota_key=q.quota_key
                    """, p -> p.setString(1, op));
            changed = s.update("""
                    UPDATE shop_orders SET pending=NULL,status=CASE WHEN status='NEW' THEN 'REJECTED' ELSE status END
                    WHERE id=? AND pending=?
                    """, p -> p.setString(1, outcome.order()).setString(2, op));
        }
        if (changed != 1) throw new IllegalStateException("Lost order reservation " + op);
        UUID ticket = outcome.owner() == null ? null : items.issueReady(s, outcome.owner(), op, "market", outcome.payload());
        s.update("UPDATE shop_order_steps SET ticket=?,state=? WHERE op=?", p -> p.setString(1, Objects.toString(ticket, null))
                .setString(2, paid ? "SETTLED" : "ROLLED_BACK").setString(3, op));
    }
}

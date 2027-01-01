package com.aether.shop.app;

import com.aether.core.db.SqlSession;
import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.shop.api.ShopEscrow.Account;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/** 各币种独立核算，已卸载扩展的历史负债仍纳入检查。 */
final class ShopAudit {
    record Line(String key, List<@Nullable Object> values) {
        Line(String key, @Nullable Object... values) { this(key, java.util.Arrays.asList(values)); }

        Component render(MessageBundle text) {
            // 岛屿、裁决人和单向票据本来就可缺省，保持原始查询值供审计使用。
            var args = new Object[values.size()];
            for (int i = 0; i < args.length; i++) {
                var value = values.get(i);
                args[i] = value == null ? text.render("audit-absent") : value;
            }
            return text.render(key, args);
        }
    }
    record Report(List<Line> issues, Set<Account> blocked) {}

    private ShopAudit() {}

    static Report check(ShopSettlement shop) {
        var blocked = EnumSet.noneOf(Account.class);
        var totals = new Object2LongOpenHashMap<BalanceKey>();
        var problems = new ArrayList<Line>();
        var ledger = shop.ledger();
        for (var account : Account.values()) {
            for (var spec : ledger.currencies().all()) {
                totals.put(new BalanceKey(AccountId.system(account.key()), spec.id()), 0L);
            }
        }
        shop.journal().pool().read(s -> {
            checkOrders(s, blocked, problems);
            s.forEachRow("""
                    SELECT escrow_account,currency_code,order_id,SUM(delta_minor) FROM shop_escrow_journal
                    WHERE state IN ('SETTLED','REFUNDED') GROUP BY escrow_account,currency_code,order_id
                    """, SqlSession.ParamBinder.NONE, row -> {
                var key = new BalanceKey(AccountId.system(row.getString(1)), CurrencyId.of(row.getString(2)));
                long amount = row.getLong(4);
                if (amount < 0 || (amount != 0 && !totals.containsKey(key))) {
                    blocked.add(Account.fromKey(key.account().ownerKey()));
                    problems.add(new Line("audit-account", row.getString(3), key.account().ownerKey(), key.currency().code()));
                }
                totals.put(key, Math.addExact(totals.getLong(key), amount));
            });
            return null;
        });
        totals.forEach((key, amount) -> {
            if (ledger.currencies().find(key.currency()) == null) return;
            long balance = ledger.balanceMinor(key.account(), key.currency());
            if (amount != balance) {
                blocked.add(Account.fromKey(key.account().ownerKey()));
                problems.add(new Line("audit-mismatch", key.account().ownerKey(), key.currency().code(), amount, balance));
            }
        });
        return new Report(List.copyOf(problems), Set.copyOf(blocked));
    }

    private static void checkOrders(SqlSession s, Set<Account> blocked, List<Line> problems) {
        s.forEachRow("SELECT DISTINCT escrow_account FROM shop_escrow_journal WHERE state='RESERVED'",
                SqlSession.ParamBinder.NONE, row -> {
                    blocked.add(Account.fromKey(row.getString(1)));
                    problems.add(new Line("audit-pending", row.getString(1)));
                });
        s.forEachRow("SELECT DISTINCT escrow_account FROM shop_fee_journal WHERE state='RESERVED'",
                SqlSession.ParamBinder.NONE, row -> {
                    blocked.add(Account.fromKey(row.getString(1)));
                    problems.add(new Line("audit-pending", row.getString(1)));
                });
        s.forEachRow("""
                SELECT o.market,o.id,o.reserved,COALESCE(SUM(j.delta_minor),0) FROM shop_orders o
                LEFT JOIN shop_escrow_journal j ON j.order_id=o.id AND j.escrow_account=o.market
                  AND j.currency_code=o.coin AND j.state IN ('SETTLED','REFUNDED')
                GROUP BY o.id HAVING o.reserved<>COALESCE(SUM(j.delta_minor),0)
                """, SqlSession.ParamBinder.NONE, row -> {
            blocked.add(Account.fromKey(row.getString(1)));
            problems.add(new Line("audit-order-error", row.getString(2)));
        });
    }

    static List<Line> report(ShopSettlement shop, int page, Report report) {
        var results = new ArrayList<>(report.issues());
        if (results.isEmpty()) results.add(new Line("audit-clear"));
        if (!report.blocked().isEmpty()) results.add(new Line("audit-blocked", report.blocked()));
        var rows = shop.journal().pool().read(s -> s.queryList("""
                SELECT op_id,kind,product_id,quantity,state,ledger_tx_id FROM shop_tx_intents
                WHERE state NOT IN ('SETTLED','ROLLED_BACK') ORDER BY updated_ms DESC,op_id LIMIT 10 OFFSET ?
                """, p -> p.setLong(1, (page - 1L) * 10), r -> new Line("audit-trade",
                        r.getString(1), r.getString(2), r.getString(3), r.getInt(4),
                        r.getString(5), r.getString(6))));
        results.addAll(rows);
        results.addAll(shop.journal().pool().read(s -> s.queryList("""
                SELECT ticket,box,op FROM shop_box_checks ORDER BY op,box,ticket LIMIT 10 OFFSET ?
                """, p -> p.setLong(1, (page - 1L) * 10), r -> new Line("audit-liquidation",
                        r.getString(3), r.getString(2), r.getString(1)))));
        results.addAll(shop.journal().pool().read(s -> s.queryList("""
                SELECT state,op,box,player,ticket FROM shop_box_trades
                WHERE state NOT IN ('SETTLED','ROLLED_BACK') ORDER BY op LIMIT 10 OFFSET ?
                """, p -> p.setLong(1, (page - 1L) * 10), r -> new Line("audit-box",
                        r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                        r.nullableString(5)))));
        results.addAll(shop.journal().pool().read(s -> s.queryList("""
                SELECT id,op_id,state FROM shop_rewards WHERE state IN ('REWARD_REVIEW','DISPATCHING')
                ORDER BY rowid LIMIT 10 OFFSET ?
                """, p -> p.setLong(1, (page - 1L) * 10), r -> new Line("audit-reward",
                        r.getString(3), r.getString(1), r.getString(2)))));
        results.addAll(shop.journal().pool().read(s -> s.queryList("""
                SELECT escrow_account,order_id,op_id,ledger_tx_id FROM shop_escrow_journal
                WHERE state='RESERVED' ORDER BY op_id LIMIT 10 OFFSET ?
                """, p -> p.setLong(1, (page - 1L) * 10), r -> new Line("audit-review",
                        r.getString(1), r.getString(2), r.getString(3), r.getString(4)))));
        results.addAll(shop.journal().pool().read(s -> s.queryList("""
                SELECT escrow_account,order_id,currency_code,SUM(delta_minor) FROM shop_escrow_journal
                WHERE state IN ('SETTLED','REFUNDED') GROUP BY escrow_account,order_id,currency_code
                HAVING SUM(delta_minor)<>0 ORDER BY escrow_account,order_id LIMIT 10 OFFSET ?
                """, p -> p.setLong(1, (page - 1L) * 10), r -> new Line("audit-balance",
                        r.getString(1), r.getString(2), r.getString(3), r.getLong(4)))));
        return results;
    }

    static List<Line> detail(ShopJournal journal, UUID op) {
        var market = journal.pool().read(s -> s.queryList("""
                SELECT o.market,o.id,o.status,o.version,o.owner,o.remaining,o.coin,o.reserved,
                       st.op,st.state,st.ticket,j.kind,j.ledger_tx_id,j.delta_minor,j.tax_minor
                FROM shop_orders o LEFT JOIN shop_order_steps st ON st.id=o.id
                LEFT JOIN shop_escrow_journal j ON j.op_id=st.op
                WHERE o.id=COALESCE((SELECT id FROM shop_order_steps WHERE op=?1),?1)
                  AND (o.id=?1 OR st.op=?1) ORDER BY st.rowid DESC LIMIT 10
                """, p -> p.setString(1, op.toString()), r -> new Line("audit-listing",
                        r.getString(1), r.getString(2), r.getString(3), r.getLong(4),
                        r.getString(5), r.getInt(6), r.getString(7), r.getLong(8),
                        r.nullableString(9), r.nullableString(10), r.nullableString(11), r.nullableString(12),
                        r.nullableString(13), r.getLong(14), r.getLong(15))));
        if (!market.isEmpty()) return market;
        var intent = journal.load(op);
        var ids = intent.ids();
        var context = journal.pool().read(s -> s.queryOne("""
                SELECT product_id,expected_version,funding,island_id,reviewer,plan_id FROM shop_tx_intents WHERE op_id=?
                """, p -> p.setString(1, op.toString()), r -> new Line("audit-context",
                        r.getString(1), r.getString(3), r.nullableString(4), r.getString(2),
                        r.nullableString(5), r.nullableString(6))));
        var prices = journal.pool().read(s -> s.queryList(
                "SELECT currency,total FROM shop_prices WHERE op_id=? ORDER BY currency",
                p -> p.setString(1, op.toString()), r -> r.getString(1) + " " + r.getLong(2)));
        var moves = journal.pool().read(s -> s.queryList(
                "SELECT pool_id,units FROM shop_moves WHERE op_id=? ORDER BY pool_id",
                p -> p.setString(1, op.toString()), r -> r.getString(1) + " × " + r.getLong(2)));
        var counters = journal.pool().read(s -> s.queryList(
                "SELECT quota_key,gross FROM shop_quota_moves WHERE op_id=? ORDER BY quota_key",
                p -> p.setString(1, op.toString()), r -> r.getString(1) + " " + r.getLong(2)));
        var rewards = journal.pool().read(s -> s.queryList(
                "SELECT id,state,command,reviewer FROM shop_rewards WHERE op_id=? ORDER BY rowid",
                p -> p.setString(1, op.toString()), r -> {
                    var reviewer = r.nullableString(4);
                    return r.getString(1) + " " + r.getString(2) + " " + r.getString(3)
                            + (reviewer == null ? "" : " " + reviewer);
                }));
        return List.of(new Line("audit-status", intent.side(), intent.phase(), intent.quantity(), intent.player()),
                java.util.Objects.requireNonNull(context),
                new Line("audit-cost", String.join(" + ", prices), moves, counters),
                new Line("audit-keys", ids.tx(), ids.refund(), ids.withdrawal(), ids.delivery(), rewards));
    }
}

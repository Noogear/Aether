package com.aether.sky.addon.bank;

import com.aether.core.config.YamlSection;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.api.SkyService;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class BankBooks implements AutoCloseable {
    private record Key(UUID island, UUID member) {}
    private record Row(Key key, long day, long spent, long net) {}
    private final Map<Key, Member> entries = new ConcurrentHashMap<>();
    private final String table;
    private final SkyService sky;
    private final YamlSection budgets;
    private final WriteBehindBatcher<Row> pending;

    BankBooks(BankPlugin plugin, SkyService sky, YamlSection config) {
        this.sky = sky;
        budgets = config.section("daily");
        table = sky.table("sky_bank_members");
        sky.storage().migrate("sky_bank", List.of(new SchemaMigration(1, "Daily allowance and net contributions", List.of(
                "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,player_id VARCHAR(36) NOT NULL," +
                        "period BIGINT NOT NULL,spent BIGINT NOT NULL,net BIGINT NOT NULL,PRIMARY KEY(island_id,player_id)," +
                        "FOREIGN KEY(island_id) REFERENCES " + sky.table("sky_islands") + "(id) ON DELETE CASCADE)"))));
        pending = new WriteBehindBatcher<>(plugin.io(BackgroundIoExecutor.IoDomain.DATABASE), 256, 1, this::persist,
                ex -> plugin.getSLF4JLogger().error("Cannot persist contribution totals", ex));
        plugin.scheduler().runAsyncRepeating(5000, 5000, pending::flushIfPending);
    }

    void load(SqlSession s) {
        s.forEachRow("SELECT island_id,player_id,period,spent,net FROM " + table, SqlSession.ParamBinder.NONE, r -> {
            Member member = get(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)));
            member.day = r.getLong(3);
            member.spent = r.getLong(4);
            member.net = r.getLong(5);
        });
    }

    private void persist(List<Row> rows) {
        sky.storage().writeTransactionVoid(s -> {
            for (var row : rows) {
                String id = row.key.island.toString();
                String player = row.key.member.toString();
                s.update("DELETE FROM " + table + " WHERE island_id=? AND player_id=?", p -> p.setString(1, id).setString(2, player));
                s.update("INSERT INTO " + table + "(island_id,player_id,period,spent,net) SELECT id,?,?,?,? FROM " +
                        sky.table("sky_islands") + " WHERE id=?", p -> p.setString(1, player).setLong(2, row.day)
                        .setLong(3, row.spent).setLong(4, row.net).setString(5, id));
            }
        });
    }

    Member get(UUID island, UUID player) { return entries.computeIfAbsent(new Key(island, player), Member::new); }
    java.util.concurrent.CompletableFuture<Integer> flush() { return pending.flushAsync(); }
    @Override public void close() { pending.close(); }

    final class Member {
        private final Key key;
        private long day, spent, reserved;
        private volatile long net;

        private Member(Key key) { this.key = key; }

        long contribution() { return net; }

        synchronized boolean reserve(long amount) {
            var period = LocalDate.now(ZoneOffset.UTC).toEpochDay();
            if (day != period) {
                day = period;
                spent = 0;
            }
            long limit = budgets.longValue(sky.role(key.island, key.member), budgets.longValue("default", 0));
            if (amount <= 0 || limit < spent || amount > limit - spent - reserved) return false;
            reserved += amount;
            return true;
        }

        synchronized void refund(long amount, long period) {
            if (day != period || amount <= 0 || amount > spent) return;
            spent -= amount;
            pending.enqueue(new Row(key, day, spent, net));
        }

        synchronized void release(long amount) { reserved -= amount; }

        synchronized void commit(long cost, long change) {
            reserved -= cost;
            spent = Math.addExact(spent, cost);
            net = java.math.BigInteger.valueOf(net).add(java.math.BigInteger.valueOf(change))
                    .max(java.math.BigInteger.valueOf(Long.MIN_VALUE)).min(java.math.BigInteger.valueOf(Long.MAX_VALUE)).longValue();
            pending.enqueue(new Row(key, day, spent, net));
        }
    }
}

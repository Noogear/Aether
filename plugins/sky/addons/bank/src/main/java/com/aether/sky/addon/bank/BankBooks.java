package com.aether.sky.addon.bank;

import com.aether.core.config.YamlCodec;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class BankBooks implements AutoCloseable {
    record Interest(long threshold, int basePpm, int excessPpm) {}

    record BankConfig(long capacity, long vipBonus, long notifyAbove, Map<String, Long> daily,
                      int machineTaxPpm, int tenantRentPpm, Interest interest, long maintenance) {
        static final YamlCodec<Interest> INTEREST_CODEC = YamlCodec.record(
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("threshold", 1_000_000L),
                YamlCodec.intRange(0, 999_999).optional("base-ppm", 500),
                YamlCodec.intRange(0, 999_999).optional("excess-ppm", 100),
                Interest::new);
        static final YamlCodec<BankConfig> CODEC = YamlCodec.record(
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("capacity", 10_000_000L),
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("vip-bonus", 0L),
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("notify-above", 100_000L),
                YamlCodec.mapOf(YamlCodec.longRange(0L, Long.MAX_VALUE)).optional("daily", Map.of("default", 0L)),
                YamlCodec.intRange(0, 999_999).optional("machine-tax-ppm", 50_000),
                YamlCodec.intRange(0, 999_999).optional("tenant-rent-ppm", 100_000),
                INTEREST_CODEC.optional("interest", new Interest(1_000_000L, 500, 100)),
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("maintenance", 100L),
                BankConfig::new);
    }

    private record Key(UUID island, UUID member) {}
    record Row(Key key, long day, long spent, long net) {}
    record Reservation(long dayEpoch, long amount) {
        Reservation {
            if (amount <= 0L) throw new IllegalArgumentException("Reservation amount must be positive: " + amount);
        }
    }

    interface RowSink extends AutoCloseable {
        void enqueue(Row row);
        CompletableFuture<Integer> flush();
        @Override void close();
    }

    private final Map<UUID, Map<UUID, Member>> entries = new ConcurrentHashMap<>();
    private final String table;
    private final String stateTable;
    private final SharedDatabaseRegistry.Handle db;
    private final BiFunction<UUID, UUID, String> roleResolver;
    private final Supplier<Map<String, Long>> budgetsSupplier;
    private final Logger log;
    private final RowSink pending;
    private volatile long lastSettledDay = Long.MIN_VALUE;

    static BankBooks create(BankPlugin plugin, SkyService sky,
                            SharedDatabaseRegistry.Handle db, Supplier<Map<String, Long>> budgetsSupplier) {
        Logger log = plugin.getSLF4JLogger();
        return new BankBooks(db, budgetsSupplier, sky::role, flusher -> {
            WriteBehindBatcher<Row> batcher = new WriteBehindBatcher<>(
                    plugin.io(BackgroundIoExecutor.IoDomain.DATABASE), 256, 32, flusher,
                    ex -> log.error("Cannot persist contribution totals", ex));
            plugin.scheduler().runAsyncRepeating(5000, 5000, batcher::flushIfPending);
            return new RowSink() {
                @Override public void enqueue(Row row) { batcher.enqueue(row); }
                @Override public CompletableFuture<Integer> flush() { return batcher.flushAsync(); }
                @Override public void close() { batcher.close(); }
            };
        }, log);
    }

    BankBooks(SharedDatabaseRegistry.Handle db,
              Supplier<Map<String, Long>> budgetsSupplier,
              BiFunction<UUID, UUID, String> roleResolver,
              Function<Consumer<List<Row>>, RowSink> sinkFactory,
              Logger log) {
        this.db = db;
        this.budgetsSupplier = budgetsSupplier;
        this.roleResolver = roleResolver;
        this.log = log;
        table = db.table("sky_bank_members");
        stateTable = db.table("sky_bank_state");
        db.pool().migrate("sky_bank", List.of(
                new SchemaMigration(1, "Daily allowance and net contributions", List.of(
                        "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,player_id VARCHAR(36) NOT NULL,"
                                + "period BIGINT NOT NULL,spent BIGINT NOT NULL,net BIGINT NOT NULL,PRIMARY KEY(island_id,player_id),"
                                + "FOREIGN KEY(island_id) REFERENCES " + db.table("sky_islands") + "(id) ON DELETE CASCADE)")),
                new SchemaMigration(2, "Persisted daily settlement marker", List.of(
                        "CREATE TABLE " + stateTable + " (meta_key VARCHAR(64) PRIMARY KEY, meta_value BIGINT NOT NULL)"))
        ));
        this.pending = sinkFactory.apply(this::persist);
    }

    void load(SqlSession s) {
        s.forEachRow("SELECT island_id,player_id,period,spent,net FROM " + table, SqlSession.ParamBinder.NONE, r -> {
            Member member = get(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)));
            member.day = r.getLong(3);
            member.spent = r.getLong(4);
            member.net = r.getLong(5);
        });
    }

    void loadState(SqlSession s) {
        Long value = s.queryOne("SELECT meta_value FROM " + stateTable + " WHERE meta_key='last_settled_day'",
                SqlSession.ParamBinder.NONE, r -> r.getLong(1));
        if (value != null) lastSettledDay = value;
    }

    long lastSettledDay() { return lastSettledDay; }

    void markSettledDay(long epochDay) {
        lastSettledDay = epochDay;
        db.pool().writeVoidAsync(s -> {
            s.update("DELETE FROM " + stateTable + " WHERE meta_key='last_settled_day'", SqlSession.ParamBinder.NONE);
            s.update("INSERT INTO " + stateTable + "(meta_key,meta_value) VALUES('last_settled_day',?)",
                    p -> p.setLong(1, epochDay));
        }).exceptionally(ex -> {
            log.error("Failed to persist last_settled_day={}", epochDay, ex);
            return null;
        });
    }

    private void persist(List<Row> rows) {
        LinkedHashMap<Key, Row> coalesced = new LinkedHashMap<>(rows.size());
        for (Row row : rows) coalesced.put(row.key, row);
        List<Row> unique = new ArrayList<>(coalesced.values());
        db.pool().writeTransactionVoid(s -> {
            s.batch("DELETE FROM " + table + " WHERE island_id=? AND player_id=?", unique,
                    (p, row) -> p.setString(1, row.key.island.toString()).setString(2, row.key.member.toString()));
            s.batch("INSERT INTO " + table + "(island_id,player_id,period,spent,net) SELECT id,?,?,?,? FROM "
                            + db.table("sky_islands") + " WHERE id=?", unique,
                    (p, row) -> p.setString(1, row.key.member.toString()).setLong(2, row.day)
                            .setLong(3, row.spent).setLong(4, row.net).setString(5, row.key.island.toString()));
        });
    }

    void onChange(SkyEvents.Changed event) {
        if (event.kind() == SkyEvents.Changed.Kind.PURGE) purgeIsland(event.island().id());
    }

    void purgeIsland(UUID islandId) {
        entries.remove(islandId);
    }

    Member get(UUID island, UUID player) {
        var byPlayer = entries.get(island);
        if (byPlayer != null) {
            Member existing = byPlayer.get(player);
            if (existing != null) return existing;
        }
        return entries.computeIfAbsent(island, ignored -> new ConcurrentHashMap<>())
                .computeIfAbsent(player, p -> new Member(new Key(island, p)));
    }
    CompletableFuture<Integer> flush() { return pending.flush(); }
    @Override public void close() { pending.close(); }

    final class Member {
        private final Key key;
        private long day, spent, reserved;
        private volatile long net;

        private Member(Key key) { this.key = key; }

        long contribution() { return net; }

        @Nullable Reservation reserve(long amount) {
            return reserve(amount, MoneyMath128.utcEpochDay(System.currentTimeMillis()));
        }

        synchronized @Nullable Reservation reserve(long amount, long period) {
            if (amount <= 0L) throw new IllegalArgumentException("Reservation amount must be positive: " + amount);
            rollover(period);
            Map<String, Long> budgets = budgetsSupplier.get();
            String role = roleResolver.apply(key.island, key.member);
            long limit = budgets.getOrDefault(role, budgets.getOrDefault("default", 0L));
            if (limit < spent || amount > limit - spent - reserved) return null;
            reserved += amount;
            return new Reservation(period, amount);
        }

        void refund(long amount, long period) {
            if (amount <= 0L) throw new IllegalArgumentException("Refund amount must be positive: " + amount);
            Row row;
            synchronized (this) {
                if (day != period) return;
                if (amount > spent) {
                    log.warn("Bank refund exceeds spend for {}: amount={}, spent={}", key, amount, spent);
                    spent = 0L;
                } else {
                    spent -= amount;
                }
                row = new Row(key, day, spent, net);
            }
            pending.enqueue(row);
        }

        synchronized void release(Reservation reservation) {
            if (reservation.dayEpoch != day) return;
            if (reserved < reservation.amount) {
                throw new IllegalStateException("Reservation underflow on release for " + key
                        + ": reserved=" + reserved + ", amount=" + reservation.amount);
            }
            reserved -= reservation.amount;
        }

        void recordDeposit(long amount) {
            if (amount <= 0L) throw new IllegalArgumentException("Deposit amount must be positive: " + amount);
            Row row;
            synchronized (this) {
                net = MoneyMath128.saturatingAdd(net, amount);
                row = new Row(key, day, spent, net);
            }
            pending.enqueue(row);
        }

        void commitWithdrawal(Reservation reservation, long cost, long netDelta) {
            if (cost < 0L) throw new IllegalArgumentException("Negative withdrawal cost: " + cost);
            Row row;
            synchronized (this) {
                rollover(reservation.dayEpoch);
                if (reservation.dayEpoch == day) {
                    if (reserved < reservation.amount) {
                        throw new IllegalStateException("Reservation underflow on commit for " + key
                                + ": reserved=" + reserved + ", amount=" + reservation.amount);
                    }
                    reserved -= reservation.amount;
                    spent = Math.addExact(spent, cost);
                }
                if (netDelta != 0L) net = MoneyMath128.saturatingAdd(net, netDelta);
                row = new Row(key, day, spent, net);
            }
            pending.enqueue(row);
        }

        void deductContribution(long delta) {
            if (delta <= 0L) throw new IllegalArgumentException("Deduction must be positive: " + delta);
            Row row;
            synchronized (this) {
                if (net <= 0L) return;
                net = Math.max(0L, net - delta);
                row = new Row(key, day, spent, net);
            }
            pending.enqueue(row);
        }

        private void rollover(long period) {
            if (period <= day) return;
            day = period;
            spent = 0L;
            reserved = 0L;
        }

        long currentDay() { return day; }
        long currentSpent() { return spent; }
    }
}

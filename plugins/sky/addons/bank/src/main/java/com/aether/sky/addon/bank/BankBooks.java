package com.aether.sky.addon.bank;

import com.aether.core.config.YamlCodec;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.sky.api.SkyService;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.ToIntBiFunction;

final class BankBooks implements AutoCloseable {
    static final int MANAGER_TIER_PRIORITY = 500;
    static final int MEMBER_TIER_PRIORITY = 100;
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
    private record Row(Key key, long day, long spent, long net, String refunds) {}
    record Reservation(long dayEpoch, long amount) {
        Reservation {
            if (amount <= 0L) throw new IllegalArgumentException("Reservation amount must be positive: " + amount);
        }
    }


    private final Map<UUID, Map<UUID, Member>> entries = new ConcurrentHashMap<>();
    private final String table;
    private final String stateTable;
    final BankPostings postings;
    private final Set<UUID> consumed = new HashSet<>();
    private final SharedDatabaseRegistry.Handle db;
    private final BiFunction<UUID, UUID, String> roleResolver;
    private final ToIntBiFunction<UUID, UUID> priorityResolver;
    private final Supplier<Map<String, Long>> budgetsSupplier;
    private final BackgroundIoExecutor io;
    private final Map<Key, Row> dirty = new ConcurrentHashMap<>();
    private volatile long lastSettledDay = Long.MIN_VALUE;

    static BankBooks create(BankPlugin plugin, SkyService sky, ResourceScope scope,
                            SharedDatabaseRegistry.Handle db, Supplier<Map<String, Long>> budgetsSupplier) {
        Logger log = plugin.getSLF4JLogger();
        var books = new BankBooks(db, budgetsSupplier, sky::role, sky::rolePriority,
                plugin.io(BackgroundIoExecutor.IoDomain.DATABASE));
        scope.own(books);
        scope.own(plugin.scheduler().runAsyncRepeating(5000, 5000, () -> {
            if (books.needsFlush()) books.flush().exceptionally(ex -> {
                log.error("Cannot persist contribution totals", ex);
                return 0;
            });
        }));
        return books;
    }

    BankBooks(SharedDatabaseRegistry.Handle db,
              Supplier<Map<String, Long>> budgetsSupplier,
              BiFunction<UUID, UUID, String> roleResolver,
              ToIntBiFunction<UUID, UUID> priorityResolver,
              BackgroundIoExecutor io) {
        this.db = db;
        this.budgetsSupplier = budgetsSupplier;
        this.roleResolver = roleResolver;
        this.priorityResolver = priorityResolver;
        table = db.table("sky_bank_members");
        stateTable = db.table("sky_bank_state");
        postings = new BankPostings(db);
        db.pool().migrate("aether_sky_bank", List.of(new SchemaMigration(1, "Island treasury", List.of(
                "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,player_id VARCHAR(36) NOT NULL,"
                        + "period BIGINT NOT NULL,spent BIGINT NOT NULL,net BIGINT NOT NULL,refunds TEXT NOT NULL,"
                        + "PRIMARY KEY(island_id,player_id))",
                "CREATE TABLE " + stateTable + " (meta_key VARCHAR(64) PRIMARY KEY, meta_value BIGINT NOT NULL)",
                postings.schema()))));
        this.io = io;
        // Financial state follows the live ledger even when Sky restores an older set of islands.
        db.pool().read(s -> {
            load(s);
            return null;
        });
    }

    private void load(SqlSession s) {
        s.forEachRow("SELECT island_id,player_id,period,spent,net,refunds FROM " + table, SqlSession.ParamBinder.NONE, r -> {
            Member member = get(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)));
            member.persisted = true;
            member.day = r.getLong(3);
            member.spent = r.getLong(4);
            member.net = r.getLong(5);
            String refunds = r.getString(6);
            if (refunds != null && !refunds.isEmpty()) member.refunds.addAll(List.of(refunds.split(",")));
        });
        Long value = s.queryOne("SELECT meta_value FROM " + stateTable + " WHERE meta_key='last_settled_day'",
                SqlSession.ParamBinder.NONE, r -> r.getLong(1));
        if (value != null) lastSettledDay = value;
    }

    long lastSettledDay() { return lastSettledDay; }

    CompletableFuture<Void> markSettledDay(long epochDay) {
        return db.pool().writeVoidAsync(s -> {
            int changed = s.update("UPDATE " + stateTable + " SET meta_value=? WHERE meta_key='last_settled_day'",
                    p -> p.setLong(1, epochDay));
            if (changed == 0 && lastSettledDay == Long.MIN_VALUE) {
                s.update("INSERT INTO " + stateTable + "(meta_key,meta_value) VALUES('last_settled_day',?)",
                        p -> p.setLong(1, epochDay));
            }
        }).thenRun(() -> lastSettledDay = epochDay);
    }

    // Only confirmed receipts can change balances. Consume their intents in the same SQL transaction.
    synchronized void complete(UUID tx, com.aether.gameplay.economy.TransferResult.@Nullable Committed receipt) {
        if (consumed.contains(tx)) return;
        if (postings.apply(this, tx, receipt)) consumed.add(tx);
    }

    private int persist() {
        List<Row> rows;
        Set<UUID> receipts;
        synchronized (this) {
            if (dirty.isEmpty() && consumed.isEmpty()) return 0;
            rows = List.copyOf(dirty.values());
            receipts = Set.copyOf(consumed);
        }
        db.pool().writeTransactionVoid(s -> {
            for (Row row : rows) writeMember(s, row);
            postings.consume(s, receipts);
        });
        synchronized (this) {
            postings.forget(receipts);
            consumed.removeAll(receipts);
            for (Row row : rows) {
                get(row.key.island, row.key.member).persisted = true;
                dirty.computeIfPresent(row.key, (key, current) -> current == row ? null : current);
            }
        }
        return rows.size();
    }

    private void writeMember(SqlSession s, Row row) {
        String island = row.key.island.toString();
        String player = row.key.member.toString();
        var member = get(row.key.island, row.key.member);
        int written;
        if (member.persisted) {
            written = s.update("UPDATE " + table + " SET period=?,spent=?,net=?,refunds=? WHERE island_id=? AND player_id=?",
                    p -> p.setLong(1, row.day).setLong(2, row.spent).setLong(3, row.net)
                            .setString(4, row.refunds).setString(5, island).setString(6, player));
        } else {
            written = s.update("INSERT INTO " + table + "(player_id,period,spent,net,refunds,island_id) VALUES(?,?,?,?,?,?)",
                    p -> p.setString(1, player).setLong(2, row.day).setLong(3, row.spent)
                            .setLong(4, row.net).setString(5, row.refunds).setString(6, island));
        }
        if (written != 1 && s.queryOne("SELECT 1 FROM " + table + " WHERE island_id=? AND player_id=?",
                p -> p.setString(1, island).setString(2, player), r -> r.getInt(1)) == null) {
            throw new IllegalStateException("Missing bank member row " + row.key);
        }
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
    private final ArrayDeque<Runnable> writes = new ArrayDeque<>();
    private @Nullable Thread writer;
    private boolean scheduled;
    private boolean closed;

    private synchronized boolean needsFlush() {
        return !closed && !scheduled && (!dirty.isEmpty() || !consumed.isEmpty());
    }

    CompletableFuture<Integer> flush() { return flush(null); }

    synchronized CompletableFuture<Integer> flush(@Nullable Runnable posting) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Bank books closed"));
        if (!scheduled) {
            if (posting == null && dirty.isEmpty() && consumed.isEmpty()) return CompletableFuture.completedFuture(0);
            try {
                io.execute(this::drain);
            } catch (RuntimeException rejected) {
                return CompletableFuture.failedFuture(rejected);
            }
            scheduled = true;
        }
        return CompletableFuture.supplyAsync(() -> {
            if (posting != null) posting.run();
            return persist();
        }, writes::addLast).copy();
    }

    private void drain() {
        synchronized (this) {
            if (writer != null && writer != Thread.currentThread()) return;
            writer = Thread.currentThread();
        }
        for (;;) {
            Runnable next;
            synchronized (this) {
                next = writes.pollFirst();
                if (next == null) {
                    writer = null;
                    scheduled = false;
                    return;
                }
            }
            next.run();
        }
    }

    @Override public void close() {
        CompletableFuture<Integer> last;
        synchronized (this) {
            if (closed) return;
            closed = true;
            last = CompletableFuture.supplyAsync(this::persist, writes::addLast);
        }
        // The closing thread can hold the last database permit. Claim queued work before waiting.
        drain();
        last.join();
    }

    final class Member {
        private final Key key;
        private boolean persisted;
        private long day, spent, reserved;
        private volatile long net;
        private final Set<String> refunds = new HashSet<>();

        private void save() {
            dirty.put(key, new Row(key, day, spent, net, String.join(",", refunds)));
        }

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
            int priority = priorityResolver.applyAsInt(key.island, key.member);
            long limit = resolveDailyLimit(budgets, role, priority);
            if (limit < spent || amount > limit - spent - reserved) return null;
            reserved += amount;
            return new Reservation(period, amount);
        }

        synchronized void refund(UUID charge, long amount) {
            if (amount <= 0L) throw new IllegalArgumentException("Refund amount must be positive: " + amount);
            if (!refunds.remove(charge + "=" + amount)) return;
            spent = Math.subtractExact(spent, amount);
            save();
        }

        synchronized void charge(UUID tx, Reservation reservation, boolean recovering, boolean expense) {
            if (recovering) {
                rollover(reservation.dayEpoch);
                if (day == reservation.dayEpoch) reserved = Math.addExact(reserved, reservation.amount);
            }
            if (expense && day == reservation.dayEpoch) refunds.add(tx + "=" + reservation.amount);
            commitWithdrawal(reservation, reservation.amount, expense ? 0 : -reservation.amount);
        }

        synchronized void release(Reservation reservation) {
            if (reservation.dayEpoch != day) return;
            if (reserved < reservation.amount) {
                throw new IllegalStateException("Reservation underflow on release for " + key
                        + ": reserved=" + reserved + ", amount=" + reservation.amount);
            }
            reserved -= reservation.amount;
        }

        synchronized void recordDeposit(long amount) {
            if (amount <= 0L) throw new IllegalArgumentException("Deposit amount must be positive: " + amount);
            net = MoneyMath128.saturatingAdd(net, amount);
            save();
        }

        synchronized void commitWithdrawal(Reservation reservation, long cost, long netDelta) {
            if (cost < 0L) throw new IllegalArgumentException("Negative withdrawal cost: " + cost);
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
            save();
        }

        synchronized void deductContribution(long delta) {
            if (delta <= 0L) throw new IllegalArgumentException("Deduction must be positive: " + delta);
            if (net <= 0L) return;
            net = Math.max(0L, net - delta);
            save();
        }

        private void rollover(long period) {
            if (period <= day) return;
            refunds.clear();
            day = period;
            spent = 0L;
            reserved = 0L;
        }

        long currentDay() { return day; }
        long currentSpent() { return spent; }
    }

    static long resolveDailyLimit(Map<String, Long> budgets, String role, int priority) {
        Long exact = budgets.get(role);
        if (exact != null) return exact;
        if (priority >= MANAGER_TIER_PRIORITY) {
            Long manager = budgets.get("manager");
            if (manager != null) return manager;
        }
        if (priority >= MEMBER_TIER_PRIORITY) {
            Long member = budgets.get("member");
            if (member != null) return member;
        }
        return budgets.getOrDefault("default", 0L);
    }
}

package com.aether.sky.addon.bank;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TransferResult;
import com.aether.sky.addon.bank.BankMemberCache.Key;
import com.aether.sky.addon.bank.BankMemberCache.Slot;
import com.aether.sky.addon.bank.BankMemberCache.WriteOp;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Coordinates member mutations, intent receipts, settlement progress, and single-writer persistence
 * over {@link BankMemberCache} and {@link BankPostings}.
 */
final class BankBooks implements AutoCloseable {
    record Snapshot(long day, long spent, long contribution) {}
    private record PendingBatch(List<WriteOp> ops, Set<UUID> receipts) {}

    private final Object persistLock = new Object();
    private final Object queueLock = new Object();
    private final Set<UUID> consumed = new HashSet<>();
    private final ArrayDeque<Runnable> writes = new ArrayDeque<>();
    private @Nullable Thread writer;
    private boolean scheduled;
    private boolean closed;

    private static final String PERSONAL = "personal/";
    private final Set<UUID> personal = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<UUID> coop = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final String stateTable;
    private volatile long interestHour = Long.MIN_VALUE;
    final BankPostings postings;
    private final BankMemberCache cache;
    private final SharedDatabaseRegistry.Handle db;
    private final Supplier<Map<String, Long>> budgetsSupplier;
    private final BackgroundIoExecutor io;
    private volatile long lastSettledDay = Long.MIN_VALUE;

    static BankBooks create(BankPlugin plugin, ResourceScope scope,
                            SharedDatabaseRegistry.Handle db, Supplier<Map<String, Long>> budgetsSupplier) {
        Logger log = plugin.getSLF4JLogger();
        var books = new BankBooks(db, budgetsSupplier,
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
              BackgroundIoExecutor io) {
        this(db, budgetsSupplier, io, BankMemberCache.DEFAULT_COLD_CACHE_SIZE);
    }

    BankBooks(SharedDatabaseRegistry.Handle db,
              Supplier<Map<String, Long>> budgetsSupplier,
              BackgroundIoExecutor io,
              int coldCacheSize) {
        this.db = db;
        this.budgetsSupplier = budgetsSupplier;
        this.io = io;
        String memberTable = db.table("sky_bank_members");
        this.stateTable = db.table("sky_bank_state");
        this.postings = new BankPostings(db);
        this.cache = new BankMemberCache(db, memberTable, io, coldCacheSize);
        // Financial state follows the live ledger even when Sky restores an older set of islands.
        db.pool().migrate("aether_sky_bank", List.of(new SchemaMigration(1, "Island treasury", List.of(
                "CREATE TABLE " + memberTable + " (island_id VARCHAR(36) NOT NULL,player_id VARCHAR(36) NOT NULL,"
                        + "period BIGINT NOT NULL,spent BIGINT NOT NULL,net BIGINT NOT NULL,refunds TEXT NOT NULL,"
                        + "PRIMARY KEY(island_id,player_id))",
                "CREATE TABLE " + stateTable + " (meta_key VARCHAR(64) PRIMARY KEY, meta_value BIGINT NOT NULL)",
                postings.schema())), new SchemaMigration(2, "Independent cash allowance", List.of(
                        "ALTER TABLE " + memberTable + " ADD COLUMN withdrawn BIGINT NOT NULL DEFAULT 0"))));
        loadSwitch(PERSONAL, personal);
        loadSwitch("coop/", coop);
        lastSettledDay = readClock("last_settled_day");
        interestHour = readClock("last_interest_hour");
    }

    private long readClock(String name) {
        Long value = db.pool().read(s -> s.queryOne("SELECT meta_value FROM " + stateTable + " WHERE meta_key=?",
                p -> p.setString(1, name), r -> r.getLong(1)));
        return value == null ? Long.MIN_VALUE : value;
    }

    private void loadSwitch(String prefix, Set<UUID> ids) {
        ids.addAll(db.pool().read(s -> s.queryList("SELECT meta_key FROM " + stateTable + " WHERE meta_key LIKE ?",
                p -> p.setString(1, prefix + "%"), r -> UUID.fromString(r.getString(1).substring(prefix.length())))));
    }

    boolean personal(UUID actor) { return personal.contains(actor); }
    boolean coop(UUID island) { return coop.contains(island); }
    CompletableFuture<Integer> personal(UUID actor, boolean enabled) { return toggle(PERSONAL, personal, actor, enabled); }
    CompletableFuture<Integer> coop(UUID island, boolean enabled) { return toggle("coop/", coop, island, enabled); }

    private CompletableFuture<Integer> toggle(String prefix, Set<UUID> ids, UUID id, boolean enabled) {
        return flush(() -> {
            if (ids.contains(id) == enabled) return;
            String sql = enabled ? "INSERT INTO " + stateTable + "(meta_key,meta_value) VALUES(?,1)"
                    : "DELETE FROM " + stateTable + " WHERE meta_key=?";
            db.pool().writeTransactionVoid(s -> s.update(sql, p -> p.setString(1, prefix + id)));
            if (enabled) ids.add(id);
            else ids.remove(id);
        });
    }

    long lastSettledDay() { return lastSettledDay; }

    long interestHour() { return interestHour; }

    CompletableFuture<Void> markSettledDay(long day) {
        return advance("last_settled_day", day, lastSettledDay).thenRun(() -> lastSettledDay = day);
    }

    CompletableFuture<Void> markInterestHour(long hour) {
        return advance("last_interest_hour", hour, interestHour).thenRun(() -> interestHour = hour);
    }

    private CompletableFuture<Void> advance(String name, long value, long old) {
        return db.pool().writeVoidAsync(s -> {
            int changed = s.update("UPDATE " + stateTable + " SET meta_value=? WHERE meta_key=?",
                    p -> p.setLong(1, value).setString(2, name));
            if (changed == 0 && old == Long.MIN_VALUE) {
                s.update("INSERT INTO " + stateTable + "(meta_key,meta_value) VALUES(?,?)",
                        p -> p.setString(1, name).setLong(2, value));
            }
        });
    }

    BankMember.@Nullable Reservation reserve(UUID island, UUID actor, SkyService.TemplateRank rank, long amount, long period) {
        return reserve(island, actor, amount, period, BankConfig.resolveDailyLimit(budgetsSupplier.get(), rank), false);
    }

    BankMember.@Nullable Reservation reserve(UUID island, UUID actor, long amount, long period, long limit, boolean cash) {
        Slot slot = cache.pinForIo(new Key(island, actor));
        try {
            return slot.member.reserve(amount, limit, period, cash);
        } finally {
            cache.releaseOp(slot);
        }
    }

    void release(UUID island, UUID actor, BankMember.Reservation reservation) {
        mutate(island, actor, m -> m.release(reservation));
    }

    void refund(UUID island, UUID actor, UUID chargeId, long amount) {
        mutate(island, actor, m -> m.refund(chargeId, amount));
    }

    void mutate(UUID island, UUID actor, Consumer<BankMember> action) {
        Slot slot = cache.pinForIo(new Key(island, actor));
        try {
            action.accept(slot.member);
        } finally {
            cache.releaseOp(slot);
        }
    }

    boolean prepareIntent(UUID tx, UUID island, UUID actor, CurrencyId coin, BankPostings.Kind kind,
                          long amount, BankMember.@Nullable Reservation reservation) {
        Slot slot = cache.pinForIo(new Key(island, actor));
        try {
            if (!postings.prepare(tx, island, actor, coin, kind, amount, reservation)) return false;
            cache.incrementPendingIntent(slot);
            return true;
        } finally {
            cache.releaseOp(slot);
        }
    }

    CompletableFuture<Long> remainingDailyAsync(UUID island, UUID actor, SkyService.TemplateRank rank, long today) {
        long limit = BankConfig.resolveDailyLimit(budgetsSupplier.get(), rank);
        if (limit <= 0L) return CompletableFuture.completedFuture(0L);
        return cache.loadReadOnlyAsync(new Key(island, actor)).thenApply(m -> m.remainingDaily(limit, today));
    }

    CompletableFuture<Object2LongMap<UUID>> loadContributionsAsync(UUID island, Set<UUID> members) {
        return cache.loadContributionsAsync(island, members);
    }

    Object2LongMap<UUID> loadContributions(UUID island, Set<UUID> members) {
        return cache.loadContributions(island, members);
    }

    Snapshot snapshot(UUID island, UUID actor) {
        BankMember m = cache.loadReadOnlyForIo(new Key(island, actor));
        return new Snapshot(m.currentDay(), m.currentSpent(), m.contribution());
    }

    void evictIslandCold(UUID islandId) { cache.evictIslandCold(islandId); }
    int pinnedCount() { return cache.pinnedCount(); }
    long coldCount() { return cache.coldCount(); }

    CompletableFuture<Void> completeAsync(UUID tx, TransferResult.@Nullable Committed receipt) {
        return io.run(() -> complete(tx, receipt));
    }

    CompletableFuture<Integer> completeAndFlush(UUID tx, TransferResult.@Nullable Committed receipt) {
        return flush(() -> complete(tx, receipt));
    }

    CompletableFuture<Integer> refundAndFlush(UUID chargeId, UUID island, UUID actor, long amount) {
        return flush(() -> {
            complete(chargeId, null);
            refund(island, actor, chargeId, amount);
        });
    }

    // Loads any cold members outside all locks, then pairs member mutation and consumed marker atomically.
    void complete(UUID tx, TransferResult.@Nullable Committed receipt) {
        synchronized (queueLock) {
            if (consumed.contains(tx)) return;
        }
        List<Key> keys = postings.affectedKeys(tx, receipt);
        if (keys == null) return;
        List<Slot> slots = cache.pinAllForIo(keys);
        try {
            postings.verify(tx, receipt);
            applyPinnedReceipt(tx, receipt, slots);
        } finally {
            cache.releaseAllOps(slots);
        }
    }

    private void applyPinnedReceipt(UUID tx, TransferResult.@Nullable Committed receipt, List<Slot> slots) {
        synchronized (persistLock) {
            synchronized (queueLock) {
                if (consumed.contains(tx)) return;
            }
            Map<Key, BankMember> targets = HashMap.newHashMap(slots.size());
            for (Slot slot : slots) targets.put(slot.key, slot.member);
            if (postings.apply(tx, receipt, key -> Objects.requireNonNull(targets.get(key), () -> "Unpinned target " + key))) {
                synchronized (queueLock) {
                    consumed.add(tx);
                }
            }
        }
    }

    private int persist() {
        PendingBatch batch = snapshotPending();
        if (batch == null) return 0;
        db.pool().writeTransactionVoid(s -> {
            for (WriteOp op : batch.ops) cache.writeMember(s, op);
            postings.consume(s, batch.receipts);
        });
        List<Key> releasedIntents = postings.forget(batch.receipts);
        synchronized (queueLock) {
            consumed.removeAll(batch.receipts);
        }
        cache.commitPersisted(batch.ops, releasedIntents);
        return batch.ops.size();
    }

    private @Nullable PendingBatch snapshotPending() {
        synchronized (persistLock) {
            List<WriteOp> ops = cache.snapshotDirtyOps();
            Set<UUID> receipts;
            synchronized (queueLock) {
                if (ops.isEmpty() && consumed.isEmpty()) return null;
                receipts = Set.copyOf(consumed);
            }
            return new PendingBatch(ops, receipts);
        }
    }

    private boolean needsFlush() {
        synchronized (queueLock) {
            return !closed && !scheduled && (cache.hasDirty() || !consumed.isEmpty());
        }
    }

    CompletableFuture<Integer> flush() { return flush(null); }

    CompletableFuture<Integer> flush(@Nullable Runnable posting) {
        synchronized (queueLock) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Bank books closed"));
            if (!scheduled) {
                if (posting == null && !cache.hasDirty() && consumed.isEmpty()) return CompletableFuture.completedFuture(0);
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
    }

    private void drain() {
        synchronized (queueLock) {
            if (writer != null && writer != Thread.currentThread()) return;
            writer = Thread.currentThread();
        }
        for (;;) {
            Runnable next;
            synchronized (queueLock) {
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
        synchronized (queueLock) {
            if (closed) return;
            closed = true;
            last = CompletableFuture.supplyAsync(this::persist, writes::addLast);
        }
        // The closing thread can hold the last database permit. Claim queued work before waiting.
        drain();
        last.join();
    }
}

package com.aether.sky.addon.bank;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.KeyedCoalescer;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Bounded L1-pinned / L2-Caffeine member cache with single-flight SQL loading and striped
 * write-epoch guards preventing stale reads from overwriting evicted updates.
 */
final class BankMemberCache {
    static final int DEFAULT_COLD_CACHE_SIZE = 16_384;
    private static final Duration COLD_TTL = Duration.ofMinutes(30);
    private static final int EPOCH_STRIPES = 64;

    record Key(UUID island, UUID member) {}
    record Row(Key key, long day, long spent, long withdrawn, long net, String refunds) {}
    record WriteOp(Slot slot, Row row, boolean alreadyPersisted) {}
    private record LoadedRow(long epoch, @Nullable Row row) {}
    private record LoadedIsland(long epoch, Map<UUID, Row> rows) {}

    static final class Slot implements BankMember.StateListener {
        final Key key;
        final BankMember member;
        private final BankMemberCache owner;
        boolean persisted;
        int activeOps;
        int pendingIntents;
        boolean hasReservation;
        boolean pinned;

        Slot(Key key, @Nullable Row row, BankMemberCache owner) {
            this.key = key;
            this.owner = owner;
            this.persisted = row != null;
            this.member = row == null
                    ? new BankMember(0L, 0L, 0L, 0L, null, this)
                    : new BankMember(row.day, row.spent, row.withdrawn, row.net, row.refunds, this);
        }

        @Override public void onReservation(boolean active) { owner.onReservation(this, active); }

        @Override
        public void onDirty(long day, long spent, long withdrawn, long net, String refunds, boolean active) {
            owner.onDirty(this, day, spent, withdrawn, net, refunds, active);
        }
    }

    private final Object stateLock = new Object();
    private final long[] islandEpochs = new long[EPOCH_STRIPES];
    private final Map<Key, Slot> pinned = new HashMap<>();
    private final Cache<Key, Slot> cold;
    private final Map<Key, Row> dirty = new HashMap<>();
    private final SharedDatabaseRegistry.Handle db;
    private final String table;
    private final KeyedCoalescer.Loads<Key, LoadedRow> memberLoads;
    private final KeyedCoalescer.Loads<UUID, LoadedIsland> islandLoads;

    BankMemberCache(SharedDatabaseRegistry.Handle db, String table, BackgroundIoExecutor io, int coldCacheSize) {
        this.db = db;
        this.table = table;
        this.memberLoads = new KeyedCoalescer.Loads<>(io);
        this.islandLoads = new KeyedCoalescer.Loads<>(io);
        this.cold = Caffeine.newBuilder().maximumSize(coldCacheSize).expireAfterAccess(COLD_TTL).build();
    }

    Slot pinForIo(Key key) {
        for (;;) {
            Slot existing = tryPinExisting(key);
            if (existing != null) return existing;
            LoadedRow loaded = memberLoads.claim(key, () -> fetchRow(key));
            Slot installed = tryInstallAndPin(key, loaded);
            if (installed != null) return installed;
        }
    }

    List<Slot> pinAllForIo(List<Key> keys) {
        if (keys.isEmpty()) return List.of();
        List<Slot> slots = new ArrayList<>(keys.size());
        try {
            for (Key key : keys) slots.add(pinForIo(key));
            return slots;
        } catch (RuntimeException | Error failure) {
            releaseAllOps(slots);
            throw failure;
        }
    }

    void releaseOp(Slot slot) {
        synchronized (stateLock) {
            slot.activeOps--;
            maybeUnpin(slot);
        }
    }

    void releaseAllOps(List<Slot> slots) {
        if (slots.isEmpty()) return;
        synchronized (stateLock) {
            for (Slot slot : slots) {
                slot.activeOps--;
                maybeUnpin(slot);
            }
        }
    }

    void incrementPendingIntent(Slot slot) {
        synchronized (stateLock) {
            if (!slot.pinned) throw new IllegalStateException("Pending intent recorded on unpinned slot " + slot.key);
            slot.pendingIntents++;
        }
    }

    CompletableFuture<BankMember> loadReadOnlyAsync(Key key) {
        Slot existing = peekCached(key);
        if (existing != null) return CompletableFuture.completedFuture(existing.member);
        return memberLoads.async(key, () -> fetchRow(key)).thenCompose(loaded -> {
            Slot installed = tryInstallColdOrExisting(key, loaded);
            return installed != null ? CompletableFuture.completedFuture(installed.member) : loadReadOnlyAsync(key);
        });
    }

    BankMember loadReadOnlyForIo(Key key) {
        for (;;) {
            Slot existing = peekCached(key);
            if (existing != null) return existing.member;
            LoadedRow loaded = memberLoads.claim(key, () -> fetchRow(key));
            Slot installed = tryInstallColdOrExisting(key, loaded);
            if (installed != null) return installed.member;
        }
    }

    CompletableFuture<Object2LongMap<UUID>> loadContributionsAsync(UUID island, Set<UUID> members) {
        if (members.isEmpty()) return CompletableFuture.completedFuture(Object2LongMaps.emptyMap());
        Object2LongMap<UUID> cached = tryReadCachedContributions(island, members);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return islandLoads.async(island, () -> fetchIslandRows(island)).thenCompose(loaded -> {
            Object2LongMap<UUID> resolved = tryInstallIslandRows(island, members, loaded);
            return resolved != null ? CompletableFuture.completedFuture(resolved) : loadContributionsAsync(island, members);
        });
    }

    Object2LongMap<UUID> loadContributions(UUID island, Set<UUID> members) {
        if (members.isEmpty()) return Object2LongMaps.emptyMap();
        for (;;) {
            Object2LongMap<UUID> cached = tryReadCachedContributions(island, members);
            if (cached != null) return cached;
            LoadedIsland loaded = islandLoads.claim(island, () -> fetchIslandRows(island));
            Object2LongMap<UUID> resolved = tryInstallIslandRows(island, members, loaded);
            if (resolved != null) return resolved;
        }
    }

    boolean hasDirty() {
        synchronized (stateLock) {
            return !dirty.isEmpty();
        }
    }

    List<WriteOp> snapshotDirtyOps() {
        synchronized (stateLock) {
            if (dirty.isEmpty()) return List.of();
            List<WriteOp> ops = new ArrayList<>(dirty.size());
            for (Row row : dirty.values()) {
                Slot slot = Objects.requireNonNull(pinned.get(row.key), () -> "Unpinned dirty member " + row.key);
                ops.add(new WriteOp(slot, row, slot.persisted));
            }
            return ops;
        }
    }

    void commitPersisted(List<WriteOp> ops, List<Key> releasedIntents) {
        synchronized (stateLock) {
            for (Key owner : releasedIntents) {
                Slot slot = pinned.get(owner);
                if (slot != null) {
                    if (slot.pendingIntents <= 0) throw new IllegalStateException("Pending intent underflow for " + owner);
                    slot.pendingIntents--;
                    maybeUnpin(slot);
                }
            }
            for (WriteOp op : ops) {
                islandEpochs[stripeOf(op.row.key.island)]++;
                op.slot.persisted = true;
                if (dirty.get(op.row.key) == op.row) dirty.remove(op.row.key);
                maybeUnpin(op.slot);
            }
        }
    }

    void writeMember(SqlSession s, WriteOp op) {
        Row row = op.row;
        String island = row.key.island.toString();
        String player = row.key.member.toString();
        int written = op.alreadyPersisted
                ? s.update("UPDATE " + table + " SET period=?,spent=?,net=?,refunds=?,withdrawn=? WHERE island_id=? AND player_id=?",
                        p -> p.setLong(1, row.day).setLong(2, row.spent).setLong(3, row.net)
                                .setString(4, row.refunds).setLong(5, row.withdrawn).setString(6, island).setString(7, player))
                : s.update("INSERT INTO " + table + "(player_id,period,spent,net,refunds,withdrawn,island_id) VALUES(?,?,?,?,?,?,?)",
                        p -> p.setString(1, player).setLong(2, row.day).setLong(3, row.spent)
                                .setLong(4, row.net).setString(5, row.refunds).setLong(6, row.withdrawn).setString(7, island));
        if (written != 1 && s.queryOne("SELECT 1 FROM " + table + " WHERE island_id=? AND player_id=?",
                p -> p.setString(1, island).setString(2, player), r -> r.getInt(1)) == null) {
            throw new IllegalStateException("Missing bank member row " + row.key);
        }
    }

    void evictIslandCold(UUID islandId) {
        cold.asMap().keySet().removeIf(key -> key.island().equals(islandId));
    }

    int pinnedCount() {
        synchronized (stateLock) {
            return pinned.size();
        }
    }

    long coldCount() {
        cold.cleanUp();
        return cold.estimatedSize();
    }

    private void onReservation(Slot slot, boolean hasReservation) {
        synchronized (stateLock) {
            if (!slot.pinned) throw new IllegalStateException("Reservation mutated on unpinned slot " + slot.key);
            slot.hasReservation = hasReservation;
        }
    }

    private void onDirty(Slot slot, long day, long spent, long withdrawn, long net, String refunds, boolean hasReservation) {
        synchronized (stateLock) {
            if (!slot.pinned) throw new IllegalStateException("Dirty mutation on unpinned slot " + slot.key);
            slot.hasReservation = hasReservation;
            islandEpochs[stripeOf(slot.key.island)]++;
            dirty.put(slot.key, new Row(slot.key, day, spent, withdrawn, net, refunds));
        }
    }

    private static int stripeOf(UUID island) {
        return island.hashCode() & (EPOCH_STRIPES - 1);
    }

    private long readEpoch(UUID island) {
        synchronized (stateLock) {
            return islandEpochs[stripeOf(island)];
        }
    }

    private @Nullable Slot peekCached(Key key) {
        synchronized (stateLock) {
            Slot hot = pinned.get(key);
            return hot != null ? hot : cold.getIfPresent(key);
        }
    }

    private @Nullable Slot tryPinExisting(Key key) {
        synchronized (stateLock) {
            Slot hot = pinned.get(key);
            if (hot != null) {
                hot.activeOps++;
                return hot;
            }
            Slot cached = cold.asMap().remove(key);
            if (cached != null) {
                cached.pinned = true;
                cached.activeOps++;
                pinned.put(key, cached);
                return cached;
            }
            return null;
        }
    }

    private @Nullable Slot tryInstallAndPin(Key key, LoadedRow loaded) {
        synchronized (stateLock) {
            Slot existing = tryPinExisting(key);
            if (existing != null) return existing;
            if (islandEpochs[stripeOf(key.island)] != loaded.epoch) return null;
            Slot created = new Slot(key, loaded.row, this);
            created.pinned = true;
            created.activeOps = 1;
            pinned.put(key, created);
            return created;
        }
    }

    private @Nullable Slot tryInstallColdOrExisting(Key key, LoadedRow loaded) {
        synchronized (stateLock) {
            Slot hot = pinned.get(key);
            if (hot != null) return hot;
            Slot cached = cold.getIfPresent(key);
            if (cached != null) return cached;
            if (islandEpochs[stripeOf(key.island)] != loaded.epoch) return null;
            Slot created = new Slot(key, loaded.row, this);
            cold.put(key, created);
            return created;
        }
    }

    private boolean mustStayPinned(Slot slot) {
        return slot.activeOps > 0 || slot.hasReservation || slot.pendingIntents > 0 || dirty.containsKey(slot.key);
    }

    private void maybeUnpin(Slot slot) {
        if (slot.pinned && !mustStayPinned(slot)) {
            pinned.remove(slot.key, slot);
            slot.pinned = false;
            cold.put(slot.key, slot);
        }
    }

    private @Nullable Object2LongMap<UUID> tryReadCachedContributions(UUID island, Set<UUID> members) {
        var result = new Object2LongOpenHashMap<UUID>(members.size());
        synchronized (stateLock) {
            for (UUID member : members) {
                Key key = new Key(island, member);
                Slot slot = pinned.get(key);
                if (slot == null) slot = cold.getIfPresent(key);
                if (slot == null) return null;
                result.put(member, slot.member.contribution());
            }
        }
        return result;
    }

    private @Nullable Object2LongMap<UUID> tryInstallIslandRows(UUID island, Set<UUID> members, LoadedIsland loaded) {
        var result = new Object2LongOpenHashMap<UUID>(members.size());
        synchronized (stateLock) {
            boolean fresh = islandEpochs[stripeOf(island)] == loaded.epoch;
            for (UUID member : members) {
                Key key = new Key(island, member);
                Slot slot = pinned.get(key);
                if (slot == null) slot = cold.getIfPresent(key);
                if (slot == null) {
                    if (!fresh) return null;
                    slot = new Slot(key, loaded.rows.get(member), this);
                    cold.put(key, slot);
                }
                result.put(member, slot.member.contribution());
            }
        }
        return result;
    }

    private LoadedRow fetchRow(Key key) {
        long epoch = readEpoch(key.island);
        Row row = db.pool().read(s -> s.queryOne(
                "SELECT period,spent,net,refunds,withdrawn FROM " + table + " WHERE island_id=? AND player_id=?",
                p -> p.setString(1, key.island.toString()).setString(2, key.member.toString()),
                r -> new Row(key, r.getLong(1), r.getLong(2), r.getLong(5), r.getLong(3), Objects.requireNonNullElse(r.getString(4), ""))));
        return new LoadedRow(epoch, row);
    }

    private LoadedIsland fetchIslandRows(UUID island) {
        long epoch = readEpoch(island);
        Map<UUID, Row> rows = new HashMap<>();
        db.pool().read(s -> {
            s.forEachRow("SELECT player_id,period,spent,net,refunds,withdrawn FROM " + table + " WHERE island_id=?",
                    p -> p.setString(1, island.toString()),
                    r -> {
                        UUID player = UUID.fromString(r.getString(1));
                        rows.put(player, new Row(new Key(island, player), r.getLong(2), r.getLong(3), r.getLong(6), r.getLong(4),
                                Objects.requireNonNullElse(r.getString(5), "")));
                    });
            return null;
        });
        return new LoadedIsland(epoch, rows);
    }
}

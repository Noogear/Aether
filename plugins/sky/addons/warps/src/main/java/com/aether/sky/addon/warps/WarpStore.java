package com.aether.sky.addon.warps;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.aether.sky.api.storage.IslandSpotColumns;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

final class WarpStore implements AutoCloseable {
    private static final int DIRTY_RECENT = 1;
    private static final int DIRTY_POPULAR = 2;
    private static final int DIRTY_PRICE = 4;
    private static final int DIRTY_ALL = DIRTY_RECENT | DIRTY_POPULAR | DIRTY_PRICE;
    private static final Comparator<Warp> BY_RECENT =
            Comparator.comparingLong(Warp::createdAtMs).reversed().thenComparing(Warp::id);
    private static final Comparator<Warp> BY_POPULAR =
            Comparator.comparingLong(Warp::visits).reversed().thenComparing(Warp::id);
    private static final Comparator<Warp> BY_PRICE =
            Comparator.comparingLong((Warp w) -> w.listing().price()).thenComparing(Warp::id);
    private static final String FIELDS = "id,island_id," + IslandSpotColumns.COLUMNS
            + ",label,category,price,secret_hash,allow_ids,locked_until,promoted_until,revision,visits,created_at";

    interface VisitSink extends AutoCloseable {
        void enqueue(UUID id);
        @Override void close();
    }

    private final SkyService sky;
    private final SharedDatabaseRegistry.Handle db;
    private final String table, stars;
    private final KeyedCoalescer.SingleFlight<UUID> favorites = new KeyedCoalescer.SingleFlight<>();
    private final Consumer<Runnable> sortScheduler;
    private final VisitSink visitSink;
    final Map<UUID, Warp> entries = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> byIsland = new ConcurrentHashMap<>();
    private final Map<String, Set<UUID>> byLowerLabel = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> starred = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> fansByWarp = new ConcurrentHashMap<>();
    private final AtomicInteger sortDirty = new AtomicInteger();
    private volatile List<UUID> sortedRecent = List.of();
    private volatile List<UUID> sortedPopular = List.of();
    private volatile List<UUID> sortedPrice = List.of();

    static WarpStore create(WarpsPlugin plugin, SkyService sky, SharedDatabaseRegistry.Handle db) {
        KeyedCoalescer<String> coalescer = plugin.scheduler().asyncCoalescer(250L, KeyedCoalescer.Mode.COALESCE_LEADING);
        return new WarpStore(sky, db, task -> coalescer.submit("plaza", task), flusher -> {
            WriteBehindBatcher<UUID> batcher = new WriteBehindBatcher<>(
                    plugin.io(BackgroundIoExecutor.IoDomain.DATABASE), 128, 16, flusher,
                    ex -> plugin.getSLF4JLogger().error("Warp visit flush failed", ex));
            var flushTask = plugin.scheduler().runAsyncRepeating(5000, 5000, batcher::flushIfPending);
            return new VisitSink() {
                @Override public void enqueue(UUID id) { batcher.enqueue(id); }
                @Override public void close() {
                    flushTask.close();
                    batcher.close();
                }
            };
        });
    }

    WarpStore(SkyService sky, SharedDatabaseRegistry.Handle db,
              Consumer<Runnable> sortScheduler, Function<Consumer<List<UUID>>, VisitSink> visitSinkFactory) {
        this.sky = sky;
        this.db = db;
        this.sortScheduler = sortScheduler;
        table = db.table("sky_warps");
        stars = db.table("sky_warp_favorites");
        db.pool().migrate("aether_sky_warps", List.of(new SchemaMigration(1, "Warp plaza", List.of(
                "CREATE TABLE " + table + "(id VARCHAR(36) PRIMARY KEY,island_id VARCHAR(36) NOT NULL," + IslandSpotColumns.DDL
                        + ",label VARCHAR(64) NOT NULL,category VARCHAR(32) NOT NULL,price BIGINT NOT NULL,secret_hash VARCHAR(160) NOT NULL,"
                        + "allow_ids TEXT NOT NULL,locked_until BIGINT NOT NULL,promoted_until BIGINT NOT NULL,revision BIGINT NOT NULL,"
                        + "visits BIGINT NOT NULL,created_at BIGINT NOT NULL,FOREIGN KEY(island_id) REFERENCES "
                        + db.table("sky_islands") + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + table + "_island ON " + table + "(island_id)",
                "CREATE TABLE " + stars + "(player_id VARCHAR(36) NOT NULL,warp_id VARCHAR(36) NOT NULL,PRIMARY KEY(player_id,warp_id),"
                        + "FOREIGN KEY(warp_id) REFERENCES " + table + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + stars + "_warp ON " + stars + "(warp_id)",
                "CREATE TABLE " + db.table("sky_warp_payouts")
                        + "(tx VARCHAR(36) PRIMARY KEY,island VARCHAR(36) NOT NULL,owner_id VARCHAR(36) NOT NULL,"
                        + "actor VARCHAR(36) NOT NULL,coin VARCHAR(64) NOT NULL,fee BIGINT NOT NULL,tax INT NOT NULL,arrived INT NOT NULL,"
                        + "charge_id VARCHAR(36) NOT NULL)"))));
        this.visitSink = visitSinkFactory.apply(this::flushVisits);
    }

    private void scheduleSort(int mask) {
        sortDirty.getAndAccumulate(mask, (cur, add) -> cur | add);
        sortScheduler.accept(this::rebuildSorted);
    }

    synchronized void rebuildSorted() {
        int mask = sortDirty.getAndSet(0);
        if (mask == 0) return;
        ArrayList<Warp> base = new ArrayList<>(entries.values());
        if ((mask & DIRTY_RECENT) != 0) sortedRecent = sortedCopy(base, BY_RECENT);
        if ((mask & DIRTY_POPULAR) != 0) sortedPopular = sortedCopy(base, BY_POPULAR);
        if ((mask & DIRTY_PRICE) != 0) sortedPrice = sortedCopy(base, BY_PRICE);
    }

    private static List<UUID> sortedCopy(ArrayList<Warp> base, Comparator<Warp> order) {
        base.sort(order);
        return base.stream().map(Warp::id).toList();
    }

    /** Ordering may lag one refresh window. Access rules and deletions must always be live. */
    Stream<Warp> sorted(String order) {
        var ids = switch (order) {
            case "POPULAR" -> sortedPopular;
            case "PRICE" -> sortedPrice;
            default -> sortedRecent;
        };
        return ids.stream().map(entries::get).filter(Objects::nonNull);
    }

    void load(SqlSession s) {
        entries.clear();
        byIsland.clear();
        byLowerLabel.clear();
        s.forEachRow("SELECT " + FIELDS + " FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            var id = UUID.fromString(row.getString(1));
            var islandId = UUID.fromString(row.getString(2));
            var listing = new Warp.Listing(row.getString(9), row.getString(10), row.getLong(11));
            var access = new Warp.Access(row.getString(12), Warp.Access.parse(row.getString(13)), row.getLong(14));
            entries.put(id, new Warp(id, islandId, IslandSpotColumns.read(row, 3), listing, access,
                    row.getLong(15), row.getLong(16), row.getLong(17), row.getLong(18)));
            byIsland.computeIfAbsent(islandId, ignored -> ConcurrentHashMap.newKeySet()).add(id);
            indexLabel(id, listing.label());
        });
        sortDirty.set(DIRTY_ALL);
        rebuildSorted();
    }

    void loadFavorites(SqlSession s) {
        starred.clear();
        fansByWarp.clear();
        s.forEachRow("SELECT player_id,warp_id FROM " + stars, SqlSession.ParamBinder.NONE, row -> {
            UUID player = UUID.fromString(row.getString(1));
            UUID warpId = UUID.fromString(row.getString(2));
            starred.computeIfAbsent(player, k -> ConcurrentHashMap.newKeySet()).add(warpId);
            fansByWarp.computeIfAbsent(warpId, k -> ConcurrentHashMap.newKeySet()).add(player);
        });
    }

    private void indexLabel(UUID id, String label) {
        byLowerLabel.computeIfAbsent(label.toLowerCase(Locale.ROOT), ignored -> ConcurrentHashMap.newKeySet()).add(id);
    }

    private void unindexLabel(UUID id, String label) {
        String key = label.toLowerCase(Locale.ROOT);
        byLowerLabel.computeIfPresent(key, (k, set) -> {
            set.remove(id);
            return set.isEmpty() ? null : set;
        });
    }

    List<Warp> byLabel(String label) {
        Set<UUID> ids = byLowerLabel.get(label.toLowerCase(Locale.ROOT));
        if (ids == null || ids.isEmpty()) return List.of();
        List<Warp> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            Warp w = entries.get(id);
            if (w != null) out.add(w);
        }
        return out;
    }

    List<Warp> ofIsland(UUID islandId) {
        Set<UUID> ids = byIsland.get(islandId);
        if (ids == null || ids.isEmpty()) return List.of();
        List<Warp> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            Warp w = entries.get(id);
            if (w != null) out.add(w);
        }
        return out;
    }

    Warp require(UUID id) {
        Warp warp = entries.get(id);
        if (warp == null) throw new SkyProblem("addons.ineligible");
        return warp;
    }

    Warp require(String key) { return require(UUID.fromString(key)); }

    Set<UUID> favoritesOf(UUID player) { return starred.getOrDefault(player, Set.of()); }

    boolean favorite(UUID player, UUID id) { return starred.getOrDefault(player, Set.of()).contains(id); }

    CompletableFuture<Void> star(UUID player, UUID id) {
        return favorites.run(player, () -> {
            var saved = starred.computeIfAbsent(player, k -> ConcurrentHashMap.newKeySet());
            boolean remove = saved.contains(id);
            String sql = remove ? "DELETE FROM " + stars + " WHERE player_id=? AND warp_id=?"
                    : "INSERT INTO " + stars + "(player_id,warp_id) VALUES(?,?)";
            return db.pool().writeVoidAsync(s -> s.update(sql, p -> p.setString(1, player.toString()).setString(2, id.toString())))
                    .thenRun(() -> {
                        if (remove) {
                            saved.remove(id);
                            fansByWarp.computeIfPresent(id, (k, set) -> {
                                set.remove(player);
                                return set.isEmpty() ? null : set;
                            });
                        } else {
                            saved.add(id);
                            fansByWarp.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(player);
                        }
                    });
        });
    }

    CompletableFuture<Void> save(Island island, Warp next) {
        return save(island, next, db.pool()::writeVoidAsync);
    }

    CompletableFuture<Void> save(Island island, Warp next,
                                 java.util.function.Function<SqlSession.SqlVoidWork, CompletableFuture<Void>> commit) {
        Warp old = entries.get(next.id());
        if (!next.island().equals(island.id())) throw new SkyProblem("errors.stale");
        if (old == null && byIsland.getOrDefault(island.id(), Set.of()).size() >= sky.cap(island, "warps", 2)) {
            throw new SkyProblem("addons.limit");
        }
        if (old == null ? next.revision() != 1 : next.revision() != old.revision() + 1) throw new SkyProblem("addons.stale");
        long createdMs = old == null ? (next.createdAtMs() > 0L ? next.createdAtMs() : System.currentTimeMillis()) : old.createdAtMs();
        return commit.apply(s -> {
            if (old == null) insert(s, next, createdMs);
            else update(s, next);
        }).thenRun(() -> {
            byIsland.computeIfAbsent(next.island(), ignored -> ConcurrentHashMap.newKeySet()).add(next.id());
            if (old != null && !old.listing().label().equalsIgnoreCase(next.listing().label())) {
                unindexLabel(next.id(), old.listing().label());
            }
            indexLabel(next.id(), next.listing().label());
            entries.compute(next.id(), (k, current) -> current == null
                    ? new Warp(k, next.island(), next.spot(), next.listing(), next.access(),
                            next.promoted(), next.revision(), 0L, createdMs)
                    : new Warp(k, next.island(), next.spot(), next.listing(), next.access(),
                            next.promoted(), next.revision(), current.visits(), current.createdAtMs()));
            scheduleSort(DIRTY_ALL);
            sky.refreshMapPois();
        });
    }

    private void insert(SqlSession s, Warp w, long now) {
        s.update("INSERT INTO " + table + "(" + FIELDS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", p ->
                IslandSpotColumns.bind(p.setString(1, w.id().toString()).setString(2, w.island().toString()), w.spot(), 3)
                        .setString(9, w.listing().label()).setString(10, w.listing().category()).setLong(11, w.listing().price())
                        .setString(12, w.access().hash()).setString(13, w.access().encode()).setLong(14, w.access().lockedUntil())
                        .setLong(15, w.promoted()).setLong(16, w.revision()).setLong(17, 0).setLong(18, now));
    }

    private void update(SqlSession s, Warp w) {
        int result = s.update("UPDATE " + table + " SET world_key=?,pos_x=?,pos_y=?,pos_z=?,yaw=?,pitch=?,label=?,category=?,"
                + "price=?,secret_hash=?,allow_ids=?,locked_until=?,promoted_until=?,revision=? WHERE id=? AND revision=?", p ->
                IslandSpotColumns.bind(p, w.spot(), 1).setString(7, w.listing().label()).setString(8, w.listing().category()).setLong(9, w.listing().price())
                        .setString(10, w.access().hash()).setString(11, w.access().encode()).setLong(12, w.access().lockedUntil())
                        .setLong(13, w.promoted()).setLong(14, w.revision()).setString(15, w.id().toString()).setLong(16, w.revision() - 1));
        if (result != 1) throw new SkyProblem("addons.stale");
    }

    CompletableFuture<Void> remove(Warp w) {
        return db.pool().writeVoidAsync(s -> {
            int result = s.update("DELETE FROM " + table + " WHERE id=? AND revision=?",
                    p -> p.setString(1, w.id().toString()).setLong(2, w.revision()));
            if (result != 1) throw new SkyProblem("addons.stale");
        }).thenRun(() -> {
            forget(w.id());
            scheduleSort(DIRTY_ALL);
            sky.refreshMapPois();
        });
    }

    void recordVisit(UUID id) {
        entries.computeIfPresent(id, (key, w) -> w.visited());
        visitSink.enqueue(id);
        scheduleSort(DIRTY_POPULAR);
    }

    void flushVisits(List<UUID> batch) {
        Object2LongOpenHashMap<UUID> counts = new Object2LongOpenHashMap<>();
        for (UUID id : batch) counts.addTo(id, 1L);
        List<Object2LongMap.Entry<UUID>> items = new ArrayList<>(counts.object2LongEntrySet());
        db.pool().writeTransactionVoid(s -> s.batch("UPDATE " + table + " SET visits=visits+? WHERE id=?", items,
                (p, entry) -> p.setLong(1, entry.getLongValue()).setString(2, entry.getKey().toString())));
    }

    void forget(UUID id) {
        Warp removed = entries.remove(id);
        if (removed != null) {
            Set<UUID> set = byIsland.get(removed.island());
            if (set != null) set.remove(id);
            unindexLabel(id, removed.listing().label());
        }
        Set<UUID> fans = fansByWarp.remove(id);
        if (fans != null) {
            for (UUID fan : fans) {
                starred.computeIfPresent(fan, (k, set) -> {
                    set.remove(id);
                    return set.isEmpty() ? null : set;
                });
            }
        }
    }

    SkyService.ResetChange reset(Island island) {
        UUID id = island.id();
        return new SkyService.ResetChange(
                s -> s.update("DELETE FROM " + table + " WHERE island_id=?", p -> p.setString(1, id.toString())),
                () -> forgetIsland(id), false);
    }

    void forgetIsland(UUID islandId) {
        Set<UUID> ids = byIsland.remove(islandId);
        if (ids != null) {
            for (UUID id : List.copyOf(ids)) forget(id);
            scheduleSort(DIRTY_ALL);
            sky.refreshMapPois();
        }
    }

    void onChanged(SkyEvents.Changed event) {
        if (event.kind() == SkyEvents.Changed.Kind.PURGE) forgetIsland(event.island().id());
    }

    @Override public void close() {
        visitSink.close();
    }
}

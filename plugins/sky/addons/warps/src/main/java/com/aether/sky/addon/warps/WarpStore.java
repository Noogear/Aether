package com.aether.sky.addon.warps;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlParams;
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
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

final class WarpStore implements AutoCloseable {
    private static final int DIRTY_RECENT = 1;
    private static final int DIRTY_POPULAR = 2;
    private static final int DIRTY_PRICE = 4;
    private static final int DIRTY_VISITS = 8;
    private static final int DIRTY_NAMES = 16;
    private static final int DIRTY_ALL = DIRTY_RECENT | DIRTY_POPULAR | DIRTY_PRICE | DIRTY_NAMES;
    private static final Comparator<Warp> BY_RECENT =
            Comparator.comparingLong(Warp::createdAtMs).reversed().thenComparing(Warp::id);
    private static final Comparator<Warp> BY_PRICE =
            Comparator.comparingLong((Warp w) -> w.listing().price()).thenComparing(Warp::id);
    private static final String FIELDS = "id,island_id," + IslandSpotColumns.COLUMNS
            + ",label,category,price,secret_hash,allow_ids,locked_until,promoted_until,revision,visits,created_at,"
            + "description,icon_spec,published,whitelist,locked,label_key";

    interface VisitSink extends AutoCloseable {
        void enqueue(UUID id);
        @Override void close();
    }

    final WarpSponsors sponsors = new WarpSponsors();
    private final SkyService sky;
    private final SharedDatabaseRegistry.Handle db;
    private final String table, stars;
    private final KeyedCoalescer.SingleFlight<UUID> favorites = new KeyedCoalescer.SingleFlight<>();
    private final Consumer<Runnable> sortScheduler;
    private final VisitSink visitSink;
    final Map<UUID, Warp> entries = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> byIsland = new ConcurrentHashMap<>();
    private final WarpNames names = new WarpNames(entries);
    private final Map<UUID, Set<UUID>> starred = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> fansByWarp = new ConcurrentHashMap<>();
    private final AtomicInteger sortDirty = new AtomicInteger();
    private volatile List<UUID> sortedRecent = List.of();
    private volatile WarpRanking.Weights weights = new WarpRanking.Weights(5, 0, id -> false);
    private volatile WarpConfig.Directory directory = WarpConfig.Directory.DEFAULT;
    volatile WarpRanking ranking = WarpRanking.EMPTY;
    private volatile List<UUID> sortedPrice = List.of();

    static WarpStore create(WarpsPlugin plugin, SkyService sky, SharedDatabaseRegistry.Handle db) {
        KeyedCoalescer<String> coalescer = plugin.scheduler().asyncCoalescer(2000L, KeyedCoalescer.Mode.COALESCE_LEADING);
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
        WarpSchema.migrate(db, table, stars);
        this.visitSink = visitSinkFactory.apply(this::flushVisits);
    }

    int count(UUID island) { return byIsland.getOrDefault(island, Set.of()).size(); }
    int favorites(UUID warp) { return fansByWarp.getOrDefault(warp, Set.of()).size(); }

    boolean publiclyOpen(Warp warp, long now) { return warp.publiclyOpen(sky, now, directory); }

    void refresh(WarpConfig.Directory next, Predicate<UUID> online) {
        if (directory != next) {
            directory = next;
            sky.refreshMapPois();
        }
        weights = new WarpRanking.Weights(next.favoriteWeight(), next.onlineBonus(), online);
        scheduleSort(DIRTY_VISITS);
    }

    private void scheduleSort(int mask) {
        if (mask == 0) return;
        sortDirty.getAndAccumulate(mask, (cur, add) -> cur | add);
        sortScheduler.accept(this::rebuildSorted);
    }

    void rebuildSorted() {
        if (publishSorted()) sky.refreshMapPois();
    }

    private synchronized boolean publishSorted() {
        int mask = sortDirty.getAndSet(0);
        if (mask == 0) return false;
        if (mask == DIRTY_VISITS) {
            var before = ranking;
            ranking = before.refresh(sky, this, weights);
            // A timed lock or inactivity window can expire without any edit or island event.
            return before.publicCounts() != ranking.publicCounts();
        }
        ArrayList<Warp> base = new ArrayList<>(entries.values());
        if ((mask & DIRTY_RECENT) != 0) sortedRecent = sortedCopy(base, BY_RECENT);
        if ((mask & DIRTY_NAMES) != 0) names.refresh(base);
        if ((mask & (DIRTY_POPULAR | DIRTY_VISITS)) != 0) {
            ranking = WarpRanking.build(sky, this, base, weights);
        }
        if ((mask & DIRTY_PRICE) != 0) sortedPrice = sortedCopy(base, BY_PRICE);
        return false;
    }

    private static List<UUID> sortedCopy(ArrayList<Warp> base, Comparator<Warp> order) {
        base.sort(order);
        return base.stream().map(Warp::id).toList();
    }

    /** Ordering may lag one refresh window. Access rules and deletions must always be live. */
    WarpPages.Order order(WarpCommands.Mode mode, UUID actor) {
        return switch (mode) {
            case POPULAR -> WarpPages.Order.of(ranking.popular(), WarpRanking.Row::id);
            case FAVORITES -> WarpPages.Order.of(ranking.favorites(), WarpRanking.Row::id);
            case NAME -> names.sorted();
            case PRICE -> WarpPages.Order.ids(sortedPrice);
            case FAV -> WarpPages.Order.ids(favoritesOf(actor).stream().map(entries::get).filter(Objects::nonNull)
                    .sorted(BY_RECENT).map(Warp::id).toList());
            default -> WarpPages.Order.ids(sortedRecent);
        };
    }

    void load(SqlSession s) {
        sponsors.clear();
        entries.clear();
        byIsland.clear();
        names.clear();
        s.forEachRow("SELECT " + FIELDS + " FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            var id = UUID.fromString(row.getString(1));
            var islandId = UUID.fromString(row.getString(2));
            var listing = new Warp.Listing(row.getString(9), row.getString(10), row.getLong(11), row.getString(19), row.getString(20));
            var access = new Warp.Access(row.getString(12), Warp.Access.parse(row.getString(13)), row.getLong(14),
                    row.getInt(21) == 1, row.getInt(22) == 1, row.getInt(23) == 1);
            entries.put(id, new Warp(id, islandId, IslandSpotColumns.read(row, 3), listing, access,
                    row.getLong(15), row.getLong(16), row.getLong(17), row.getLong(18)));
            sponsors.updated(id, row.getLong(15));
            byIsland.computeIfAbsent(islandId, ignored -> ConcurrentHashMap.newKeySet()).add(id);
            names.indexLabel(id, listing.label());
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
        scheduleSort(DIRTY_POPULAR);
    }

    List<Warp> byLabel(String label) { return names.byLabel(label); }

    List<String> suggest(String prefix, Predicate<Warp> visible) { return names.suggest(prefix, visible); }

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

    @Nullable Warp findId(String key) {
        if (key.length() != 36) return null;
        try {
            return entries.get(UUID.fromString(key));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    Set<UUID> favoritesOf(UUID player) { return starred.getOrDefault(player, Set.of()); }

    boolean favorite(UUID player, UUID id) { return starred.getOrDefault(player, Set.of()).contains(id); }

    CompletableFuture<Void> star(UUID player, UUID id) {
        return favorites.run(player, () -> {
            boolean remove = favorite(player, id);
            String sql = remove ? "DELETE FROM " + stars + " WHERE player_id=? AND warp_id=?"
                    : "INSERT INTO " + stars + "(player_id,warp_id) VALUES(?,?)";
            return db.pool().writeVoidAsync(s -> s.update(sql, p -> p.setString(1, player.toString()).setString(2, id.toString())))
                    .thenRun(() -> {
                        entries.computeIfPresent(id, (k, w) -> {
                            updateMembership(starred, player, id, remove);
                            updateMembership(fansByWarp, id, player, remove);
                            return w;
                        });
                        scheduleSort(DIRTY_POPULAR);
                    });
        });
    }

    private static void updateMembership(Map<UUID, Set<UUID>> map, UUID key, UUID value, boolean remove) {
        map.compute(key, (k, existing) -> {
            var set = existing == null ? ConcurrentHashMap.<UUID>newKeySet() : existing;
            if (remove) set.remove(value);
            else set.add(value);
            return set.isEmpty() ? null : set;
        });
    }

    private void checkSave(Island island, Warp next, @Nullable Warp old) {
        if (!next.island().equals(island.id()) || old != null && !old.island().equals(island.id())) throw new SkyProblem("errors.stale");
        if (old == null && byIsland.getOrDefault(island.id(), Set.of()).size() >= sky.cap(island, "warps", 2)) {
            throw new SkyProblem("addons.limit");
        }
        if (old == null ? next.revision() != 1 : next.revision() != old.revision() + 1) throw new SkyProblem("addons.stale");
        if (old == null || !old.listing().label().equals(next.listing().label())) checkUnique(next);
    }

    private void checkUnique(Warp next) {
        var key = WarpNames.key(next.listing().label());
        for (var other : ofIsland(next.island())) {
            if (!other.id().equals(next.id()) && WarpNames.key(other.listing().label()).equals(key)) {
                throw new SkyProblem("addons.warp-duplicate");
            }
        }
    }

    CompletableFuture<Void> save(Island island, Warp next) {
        return save(island, next, db.pool()::writeVoidAsync);
    }

    CompletableFuture<Void> save(Island island, Warp next,
                                 Function<SqlSession.SqlVoidWork, CompletableFuture<Void>> commit) {
        Warp old = entries.get(next.id());
        checkSave(island, next, old);
        long createdMs = old == null ? (next.createdAtMs() > 0L ? next.createdAtMs() : System.currentTimeMillis()) : old.createdAtMs();
        return commit.apply(s -> {
            if (old == null) insert(s, next, createdMs);
            else update(s, next);
        }).thenRun(() -> {
            if (old == null || old.promoted() != next.promoted()) sponsors.updated(next.id(), next.promoted());
            if (old == null) byIsland.computeIfAbsent(next.island(), ignored -> ConcurrentHashMap.newKeySet()).add(next.id());
            boolean renamed = old == null || !old.listing().label().equals(next.listing().label());
            if (renamed) {
                if (old != null) names.unindexLabel(next.id(), old.listing().label());
                names.indexLabel(next.id(), next.listing().label());
            }
            entries.compute(next.id(), (k, current) -> current == null
                    ? new Warp(k, next.island(), next.spot(), next.listing(), next.access(),
                            next.promoted(), next.revision(), 0L, createdMs)
                    : new Warp(k, next.island(), next.spot(), next.listing(), next.access(),
                            next.promoted(), next.revision(), current.visits(), current.createdAtMs()));
            refreshIndexes(old, next, renamed);
        });
    }

    private void refreshIndexes(@Nullable Warp old, Warp next, boolean renamed) {
        if (old == null) {
            scheduleSort(DIRTY_ALL);
            sky.refreshMapPois();
            return;
        }
        boolean visibility = !old.access().equals(next.access()) || !old.spot().equals(next.spot());
        int changes = renamed ? DIRTY_NAMES : 0;
        if (old.listing().price() != next.listing().price()) changes |= DIRTY_PRICE;
        if (visibility) changes |= DIRTY_VISITS;
        scheduleSort(changes);
        if (renamed || visibility || !old.listing().category().equals(next.listing().category())) sky.refreshMapPois();
    }

    private void insert(SqlSession s, Warp w, long now) {
        s.update("INSERT INTO " + table + "(" + FIELDS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", p -> metadata(w, 19,
                IslandSpotColumns.bind(p.setString(1, w.id().toString()).setString(2, w.island().toString()), w.spot(), 3)
                        .setString(9, w.listing().label()).setString(10, w.listing().category()).setLong(11, w.listing().price())
                        .setString(12, w.access().hash()).setString(13, w.access().encode()).setLong(14, w.access().lockedUntil())
                        .setLong(15, w.promoted()).setLong(16, w.revision()).setLong(17, 0).setLong(18, now)));
    }

    private static void metadata(Warp w, int first, SqlParams p) {
        p.setString(first, w.listing().description()).setString(first + 1, w.listing().icon())
                .setInt(first + 2, w.access().published() ? 1 : 0).setInt(first + 3, w.access().whitelist() ? 1 : 0)
                .setInt(first + 4, w.access().locked() ? 1 : 0).setString(first + 5, WarpNames.key(w.listing().label()));
    }

    private void update(SqlSession s, Warp w) {
        int result = s.update("UPDATE " + table + " SET world_key=?,pos_x=?,pos_y=?,pos_z=?,yaw=?,pitch=?,label=?,category=?,"
                + "price=?,secret_hash=?,allow_ids=?,locked_until=?,promoted_until=?,revision=?,description=?,icon_spec=?,"
                + "published=?,whitelist=?,locked=?,label_key=? WHERE id=? AND revision=?", p -> metadata(w, 15,
                IslandSpotColumns.bind(p, w.spot(), 1).setString(7, w.listing().label()).setString(8, w.listing().category()).setLong(9, w.listing().price())
                        .setString(10, w.access().hash()).setString(11, w.access().encode()).setLong(12, w.access().lockedUntil())
                        .setLong(13, w.promoted()).setLong(14, w.revision()).setString(21, w.id().toString()).setLong(22, w.revision() - 1)));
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
        if (entries.computeIfPresent(id, (key, w) -> w.visited()) == null) return;
        visitSink.enqueue(id);
        scheduleSort(DIRTY_VISITS);
    }

    void flushVisits(List<UUID> batch) {
        Object2LongOpenHashMap<UUID> counts = new Object2LongOpenHashMap<>();
        for (UUID id : batch) counts.addTo(id, 1L);
        List<Object2LongMap.Entry<UUID>> items = new ArrayList<>(counts.object2LongEntrySet());
        db.pool().writeTransactionVoid(s -> s.batch("UPDATE " + table + " SET visits=visits+? WHERE id=?", items,
                (p, entry) -> p.setLong(1, entry.getLongValue()).setString(2, entry.getKey().toString())));
    }

    void forget(UUID id) {
        sponsors.updated(id, 0);
        Warp removed = entries.remove(id);
        if (removed != null) {
            updateMembership(byIsland, removed.island(), id, true);
            names.unindexLabel(id, removed.listing().label());
        }
        Set<UUID> fans = fansByWarp.remove(id);
        if (fans != null) {
            for (UUID fan : fans) updateMembership(starred, fan, id, true);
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

    void restoreAdvertisements() {
        // Soft-deleted islands still have rows in storage, but must not reserve an active slot.
        for (UUID id : sponsors.advertised(System.currentTimeMillis())) {
            var warp = entries.get(id);
            if (warp == null || sky.island(warp.island()) == null) sponsors.updated(id, 0);
        }
    }

    void onChanged(SkyEvents.Changed event) {
        UUID id = event.island().id();
        if (!byIsland.containsKey(id)) return;
        switch (event.kind()) {
            case PURGE -> forgetIsland(id);
            case DELETE, RESTORE -> {
                boolean restored = event.kind() == SkyEvents.Changed.Kind.RESTORE;
                for (var warp : ofIsland(id)) sponsors.updated(warp.id(), restored ? warp.promoted() : 0);
                scheduleSort(DIRTY_VISITS);
            }
            case RESET, TRANSFER, SETTINGS, RESIZE -> scheduleSort(DIRTY_VISITS);
            default -> { }
        }
    }

    @Override public void close() {
        visitSink.close();
    }
}

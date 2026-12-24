package com.aether.sky.addon.warps;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class WarpStore implements Listener {
    private static final String FIELDS = "id,island_id," + IslandSpot.COLUMNS +
            ",label,category,price,secret_hash,allow_ids,locked_until,promoted_until,revision,visits,created_at";
    private final SkyService sky;
    private final String table, stars;
    private final KeyedCoalescer.SingleFlight<UUID> favorites = new KeyedCoalescer.SingleFlight<>();
    final Map<UUID, Warp> entries = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> starred = new ConcurrentHashMap<>();
    private final Map<UUID, java.time.Instant> created = new ConcurrentHashMap<>();

    WarpStore(SkyService sky) {
        this.sky = sky;
        table = sky.table("sky_warps");
        stars = sky.table("sky_warp_favorites");
        sky.storage().migrate("sky_warps", List.of(new SchemaMigration(1, "Warp plaza", List.of(
                "CREATE TABLE " + table + "(id VARCHAR(36) PRIMARY KEY,island_id VARCHAR(36) NOT NULL," + IslandSpot.DDL +
                        ",label VARCHAR(64) NOT NULL,category VARCHAR(32) NOT NULL,price BIGINT NOT NULL,secret_hash VARCHAR(160) NOT NULL," +
                        "allow_ids TEXT NOT NULL,locked_until BIGINT NOT NULL,promoted_until BIGINT NOT NULL,revision BIGINT NOT NULL," +
                        "visits BIGINT NOT NULL,created_at BIGINT NOT NULL,FOREIGN KEY(island_id) REFERENCES " +
                        sky.table("sky_islands") + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + table + "_island ON " + table + "(island_id)",
                "CREATE TABLE " + stars + "(player_id VARCHAR(36) NOT NULL,warp_id VARCHAR(36) NOT NULL,PRIMARY KEY(player_id,warp_id)," +
                        "FOREIGN KEY(warp_id) REFERENCES " + table + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + stars + "_warp ON " + stars + "(warp_id)"))));
    }

    void load(SqlSession s) {
        s.forEachRow("SELECT " + FIELDS + " FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            var id = UUID.fromString(row.getString(1));
            var listing = new Warp.Listing(row.getString(9), row.getString(10), row.getLong(11));
            var access = new Warp.Access(row.getString(12), Warp.Access.parse(row.getString(13)), row.getLong(14));
            entries.put(id, new Warp(id, UUID.fromString(row.getString(2)), IslandSpot.read(row, 3), listing, access,
                    row.getLong(15), row.getLong(16), row.getLong(17)));
            created.put(id, java.time.Instant.ofEpochMilli(row.getLong(18)));
        });
        s.forEachRow("SELECT player_id,warp_id FROM " + stars, SqlSession.ParamBinder.NONE, row ->
                starred.computeIfAbsent(UUID.fromString(row.getString(1)), k -> ConcurrentHashMap.newKeySet()).add(UUID.fromString(row.getString(2))));
    }

    long created(Warp w) { return created.getOrDefault(w.id(), java.time.Instant.EPOCH).toEpochMilli(); }

    Warp require(String key) {
        var warp = entries.get(UUID.fromString(key));
        if (warp == null) throw new SkyProblem("addons.ineligible");
        return warp;
    }

    boolean favorite(UUID player, UUID id) { return starred.getOrDefault(player, Set.of()).contains(id); }

    CompletableFuture<Void> star(UUID player, UUID id) {
        return favorites.run(player, () -> {
            var saved = starred.computeIfAbsent(player, k -> ConcurrentHashMap.newKeySet());
            boolean remove = saved.contains(id);
            String sql = remove ? "DELETE FROM " + stars + " WHERE player_id=? AND warp_id=?" :
                    "INSERT INTO " + stars + "(player_id,warp_id) VALUES(?,?)";
            return sky.storage().writeVoidAsync(s -> s.update(sql, p -> p.setString(1, player.toString()).setString(2, id.toString())))
                    .thenRun(() -> {
                        if (remove) saved.remove(id);
                        else saved.add(id);
                    });
        });
    }

    CompletableFuture<Void> save(Island island, Warp next) {
        Warp old = entries.get(next.id());
        if (!next.island().equals(island.id())) throw new SkyProblem("errors.stale");
        if (old == null && count(island) >= sky.cap(island, "warps", 2)) throw new SkyProblem("addons.limit");
        if (old == null ? next.revision() != 1 : next.revision() != old.revision() + 1) throw new SkyProblem("addons.stale");
        long now = System.currentTimeMillis();
        return sky.storage().writeVoidAsync(s -> {
            if (old == null) insert(s, next, now);
            else update(s, next);
        }).thenRun(() -> {
            created.putIfAbsent(next.id(), java.time.Instant.ofEpochMilli(now));
            entries.compute(next.id(), (k, current) -> current == null ? next : new Warp(k, next.island(), next.spot(),
                    next.listing(), next.access(), next.promoted(), next.revision(), current.visits()));
        });
    }

    private long count(Island island) {
        return entries.values().stream().filter(w -> w.island().equals(island.id())).count();
    }

    private void insert(SqlSession s, Warp w, long now) {
        s.update("INSERT INTO " + table + "(" + FIELDS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", p ->
                w.spot().bind(p.setString(1, w.id().toString()).setString(2, w.island().toString()), 3)
                        .setString(9, w.listing().label()).setString(10, w.listing().category()).setLong(11, w.listing().price())
                        .setString(12, w.access().hash()).setString(13, w.access().encode()).setLong(14, w.access().lockedUntil())
                        .setLong(15, w.promoted()).setLong(16, w.revision()).setLong(17, 0).setLong(18, now));
    }

    private void update(SqlSession s, Warp w) {
        int result = s.update("UPDATE " + table + " SET world_key=?,pos_x=?,pos_y=?,pos_z=?,yaw=?,pitch=?,label=?,category=?," +
                "price=?,secret_hash=?,allow_ids=?,locked_until=?,promoted_until=?,revision=? WHERE id=? AND revision=?", p ->
                w.spot().bind(p, 1).setString(7, w.listing().label()).setString(8, w.listing().category()).setLong(9, w.listing().price())
                        .setString(10, w.access().hash()).setString(11, w.access().encode()).setLong(12, w.access().lockedUntil())
                        .setLong(13, w.promoted()).setLong(14, w.revision()).setString(15, w.id().toString()).setLong(16, w.revision() - 1));
        if (result != 1) throw new SkyProblem("addons.stale");
    }

    CompletableFuture<Void> remove(Warp w) {
        return sky.storage().writeVoidAsync(s -> {
            int result = s.update("DELETE FROM " + table + " WHERE id=? AND revision=?",
                    p -> p.setString(1, w.id().toString()).setLong(2, w.revision()));
            if (result != 1) throw new SkyProblem("addons.stale");
        }).thenRun(() -> forget(w.id()));
    }

    CompletableFuture<Void> visited(UUID id) {
        return sky.storage().writeVoidAsync(s -> s.update("UPDATE " + table + " SET visits=visits+1 WHERE id=?",
                p -> p.setString(1, id.toString()))).thenRun(() -> entries.computeIfPresent(id, (key, w) -> w.visited()));
    }

    private void forget(UUID id) {
        entries.remove(id);
        created.remove(id);
        starred.values().forEach(set -> set.remove(id));
    }

    @EventHandler public void purge(SkyChangeEvent event) {
        if (event.kind() != SkyChangeEvent.Kind.PURGE) return;
        entries.values().stream().filter(w -> w.island().equals(event.island().id())).map(Warp::id).toList().forEach(this::forget);
    }
}

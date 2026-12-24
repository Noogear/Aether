package com.aether.sky.addon.scanner;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.core.registry.TypeRegistry;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyReadyEvent;
import com.aether.sky.api.SkyService;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class Growth implements IslandGrowthService, RegionQuotaProvider, IslandModifierService.Provider, Listener {
    private record Level(int value) {}
    private final Map<UUID, Map<String, Level>> levels = new ConcurrentHashMap<>();
    private final TypeRegistry<UpgradeNode> tree;
    private final SkyService sky;
    private final com.aether.engine.runtime.AetherScheduler scheduler;
    private final String table;
    private volatile List<Rank> ranks = List.of();
    private volatile Map<UUID, Rank> index = Map.of();

    Growth(SkyService sky, TypeRegistry<UpgradeNode> tree, com.aether.engine.runtime.AetherScheduler scheduler) {
        this.scheduler = scheduler;
        this.sky = sky;
        this.tree = tree;
        table = sky.table("sky_island_upgrades");
        sky.storage().migrate("sky_growth", List.of(new SchemaMigration(1, "Upgrade progress", List.of(
                "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,node_id VARCHAR(64) NOT NULL,tier INT NOT NULL," +
                        "PRIMARY KEY(island_id,node_id),FOREIGN KEY(island_id) REFERENCES " + sky.table("sky_islands") + "(id) ON DELETE CASCADE)"))));
    }

    void load(SqlSession s) {
        s.forEachRow("SELECT island_id,node_id,tier FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            UUID id = UUID.fromString(row.getString(1));
            levels.computeIfAbsent(id, ignored -> new ConcurrentHashMap<>()).put(row.getString(2), new Level(row.getInt(3)));
        });
    }

    @EventHandler
    public void ready(SkyReadyEvent event) {
        scheduler.runAsync(this::rebuild);
    }

    int level(UUID id, String key) {
        var entry = levels.getOrDefault(id, Map.of()).get(key);
        return entry == null ? 0 : entry.value();
    }

    CompletableFuture<Island> purchase(Island island, UUID actor, UpgradeNode node, int next, int size) {
        if (level(island.id(), node.id()) != next - 1) throw new SkyProblem("errors.stale");
        return sky.spend(actor, island.id(), node.price(next), "upgrade/" + node.id(), () ->
                sky.geometry().setSizeChunks(island, size, actor, session -> persist(session, island.id(), node.id(), next)))
                .thenApply(result -> {
                    levels.computeIfAbsent(island.id(), ignored -> new ConcurrentHashMap<>()).put(node.id(), new Level(next));
                    rebuild();
                    sky.changed(result, SkyChangeEvent.Kind.GROWTH);
                    return result;
                });
    }

    private void persist(SqlSession s, UUID id, String node, int next) {
        int written;
        if (next == 1) written = s.update("INSERT INTO " + table + "(island_id,node_id,tier) VALUES(?,?,1)",
                p -> p.setString(1, id.toString()).setString(2, node));
        else written = s.update("UPDATE " + table + " SET tier=? WHERE island_id=? AND node_id=? AND tier=?",
                p -> p.setInt(1, next).setString(2, id.toString()).setString(3, node).setInt(4, next - 1));
        if (written != 1) throw new SkyProblem("errors.stale");
    }

    @EventHandler
    public void change(SkyChangeEvent event) {
        switch (event.kind()) {
            case PURGE -> levels.remove(event.island().id());
            case CREATE, DELETE, RESTORE -> scheduler.runAsync(this::rebuild);
            default -> {}
        }
    }

    private long score(UUID island) {
        long result = 0;
        for (var node : tree.values()) result += (long) level(island, node.id()) * node.points();
        return result;
    }

    private synchronized void rebuild() {
        var ordered = sky.islands().stream().map(i -> new Rank(i.id(), score(i.id()), 0))
                .sorted(Comparator.comparingLong(Rank::level).reversed().thenComparing(Rank::island)).toList();
        var next = new java.util.LinkedHashMap<UUID, Rank>();
        for (var row : ordered) next.put(row.island(), new Rank(row.island(), row.level(), next.size() + 1));
        index = Map.copyOf(next);
        ranks = List.copyOf(next.values());
    }

    @Override public Rank rank(UUID id) {
        var rank = index.get(id);
        return rank == null ? new Rank(id, score(id), 0) : rank;
    }
    @Override public List<Rank> top(int count) {
        var snapshot = ranks;
        return snapshot.subList(0, Math.clamp(count, 0, snapshot.size()));
    }

    @Override public String id() { return "sky_scanner"; }
    @Override public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) { return null; }

    @Override
    public int quotaCap(RegionIdentity region, String key) {
        if (!region.scope().equals("island") || Set.of("bank_capacity_minor", "machine_boost", "island_fly").contains(key)) return -1;
        var node = tree.find(key);
        if (node == null) return -1;
        UUID id = UUID.fromString(region.regionId());
        if ("size".equals(key)) {
            Island island = sky.island(id);
            return island == null ? -1 : island.area().sizeChunks();
        }
        return Math.toIntExact(node.base() + node.step() * level(id, key));
    }

    @Override public long bonus(UUID island, String key) {
        var node = tree.find(key);
        return "bank_capacity_minor".equals(key) && node != null ? node.step() * level(island, key) : 0;
    }

    @Override public double factor(UUID island, String key) {
        var node = tree.find(key);
        return "machine_boost".equals(key) && node != null ? 1.0 + node.step() * level(island, key) / 100.0 : 1.0;
    }
}

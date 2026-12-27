package com.aether.sky.addon.growth;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class Growth implements IslandGrowthService, RegionQuotaProvider, IslandModifierService.Provider {
    private static final Set<String> MODIFIER_ONLY = Set.of("bank_capacity_minor", "machine_boost");
    private static final Comparator<Rank> RANK_ORDER =
            Comparator.comparingLong(Rank::level).reversed().thenComparing(Rank::island);

    private record IslandTiers(Object2IntMap<String> tiers, long cachedScore, long scoreEpoch) {}

    private final Map<UUID, IslandTiers> levels = new ConcurrentHashMap<>();
    private final Map<String, IslandTiers> levelsByIdStr = new ConcurrentHashMap<>();
    private final Supplier<UpgradeNode.Config> configSupplier;
    private final SkyService sky;
    private final Consumer<Runnable> rebuildScheduler;
    private final String table;
    private volatile List<Rank> ranks = List.of();
    private volatile Map<UUID, Rank> index = Map.of();

    Growth(SkyService sky, SharedDatabaseRegistry.Handle db, Supplier<UpgradeNode.Config> configSupplier, AetherScheduler scheduler) {
        this(sky, db, configSupplier, coalescing(scheduler));
    }

    private static Consumer<Runnable> coalescing(AetherScheduler scheduler) {
        KeyedCoalescer<String> coalescer = scheduler.asyncCoalescer(1500L, KeyedCoalescer.Mode.COALESCE_LEADING);
        return task -> coalescer.submit("ranks", task);
    }

    Growth(SkyService sky, SharedDatabaseRegistry.Handle db, Supplier<UpgradeNode.Config> configSupplier, Consumer<Runnable> rebuildScheduler) {
        this.sky = sky;
        this.configSupplier = configSupplier;
        this.rebuildScheduler = rebuildScheduler;
        table = db.table("sky_island_upgrades");
        db.pool().migrate("sky_growth", List.of(new SchemaMigration(1, "Upgrade progress", List.of(
                "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,node_id VARCHAR(64) NOT NULL,tier INT NOT NULL,"
                        + "PRIMARY KEY(island_id,node_id),FOREIGN KEY(island_id) REFERENCES "
                        + db.table("sky_islands") + "(id) ON DELETE CASCADE)"))));
    }

    AetherRegistry<UpgradeNode> tree() { return configSupplier.get().nodes(); }

    void load(SqlSession s) {
        levels.clear();
        levelsByIdStr.clear();
        UpgradeNode.Config cfg = configSupplier.get();
        s.forEachRow("SELECT island_id,node_id,tier FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            UUID id = UUID.fromString(row.getString(1));
            int tier = row.getInt(3);
            String node = row.getString(2);
            putTier(id, row.getString(1), node, tier, cfg);
        });
    }

    void scheduleRebuild() {
        rebuildScheduler.accept(this::rebuild);
    }

    int level(UUID id, String key) {
        IslandTiers snap = levels.get(id);
        return snap == null ? 0 : snap.tiers().getInt(key);
    }

    private void setLevel(UUID id, String key, int tier) {
        putTier(id, id.toString(), key, tier, configSupplier.get());
    }

    private void putTier(UUID id, String idStr, String key, int tier, UpgradeNode.Config cfg) {
        IslandTiers updated = levels.compute(id, (k, existing) -> {
            Object2IntOpenHashMap<String> copy = existing == null
                    ? new Object2IntOpenHashMap<>()
                    : new Object2IntOpenHashMap<>(existing.tiers());
            copy.put(key, tier);
            long score = computeScore(copy, cfg);
            return new IslandTiers(Object2IntMaps.unmodifiable(copy), score, cfg.epoch());
        });
        levelsByIdStr.put(idStr, updated);
    }

    private void removeIsland(UUID id) {
        levels.remove(id);
        levelsByIdStr.remove(id.toString());
    }

    CompletableFuture<Island> purchase(Island island, UUID actor, UpgradeNode node, int next, int size) {
        UUID id = island.id();
        String key = node.id();
        if (tree().require(key) != node || level(id, key) != next - 1) throw new SkyProblem("errors.stale");
        SqlSession.SqlVoidWork write = session -> {
            if (tree().require(key) != node || level(id, key) != next - 1) throw new SkyProblem("errors.stale");
            for (String required : node.requires()) {
                if (level(id, required) == 0) throw new SkyProblem("errors.stale");
            }
            persist(session, id, key, next);
        };
        Runnable committed = () -> setLevel(id, key, next);
        CompletableFuture<Island> purchase = "size".equals(key)
                ? sky.expand(island, actor, size, node.price(next), write, committed)
                : sky.exclusive(island, actor, "upgrade", () ->
                        sky.purchase(actor, island, node.price(next), "upgrade/" + key, write).thenRun(committed).thenApply(v -> island));
        return purchase.thenApply(updated -> {
            scheduleRebuild();
            sky.changed(null, updated, SkyEvents.Changed.Kind.GROWTH, actor);
            return updated;
        });
    }

    private void persist(SqlSession s, UUID id, String node, int next) {
        int written;
        if (next == 1) {
            written = s.update("INSERT INTO " + table + "(island_id,node_id,tier) VALUES(?,?,1)",
                    p -> p.setString(1, id.toString()).setString(2, node));
        } else {
            written = s.update("UPDATE " + table + " SET tier=? WHERE island_id=? AND node_id=? AND tier=?",
                    p -> p.setInt(1, next).setString(2, id.toString()).setString(3, node).setInt(4, next - 1));
        }
        if (written != 1) throw new SkyProblem("errors.stale");
    }

    SkyService.@Nullable ResetChange reset(Island island) {
        if (configSupplier.get().resetKeepsUpgrades()) return null;
        UUID id = island.id();
        return new SkyService.ResetChange(
                s -> s.update("DELETE FROM " + table + " WHERE island_id=?", p -> p.setString(1, id.toString())),
                () -> removeIsland(id), level(id, "size") > 0);
    }

    void change(SkyEvents.Changed event) {
        UUID id = event.island().id();
        switch (event.kind()) {
            case PURGE -> {
                removeIsland(id);
                scheduleRebuild();
            }
            case CREATE, DELETE, RESET, RESTORE -> scheduleRebuild();
            default -> {}
        }
    }

    private static long computeScore(Object2IntMap<String> tiers, UpgradeNode.Config cfg) {
        long result = 0;
        for (var node : cfg.nodes().values()) result += (long) tiers.getInt(node.id()) * node.points();
        return result;
    }

    private long score(UUID island, UpgradeNode.Config cfg) {
        IslandTiers snap = levels.get(island);
        if (snap == null) return 0L;
        if (snap.scoreEpoch() == cfg.epoch()) return snap.cachedScore();
        long computed = computeScore(snap.tiers(), cfg);
        IslandTiers refreshed = new IslandTiers(snap.tiers(), computed, cfg.epoch());
        if (levels.replace(island, snap, refreshed)) levelsByIdStr.put(island.toString(), refreshed);
        return computed;
    }

    private synchronized void rebuild() {
        UpgradeNode.Config cfg = configSupplier.get();
        var islands = sky.islands();
        List<Rank> ordered = new ArrayList<>(islands.size());
        for (Island island : islands) ordered.add(new Rank(island.id(), score(island.id(), cfg), 0));
        ordered.sort(RANK_ORDER);
        var next = new LinkedHashMap<UUID, Rank>(ordered.size());
        List<Rank> list = new ArrayList<>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            Rank row = ordered.get(i);
            Rank ranked = new Rank(row.island(), row.level(), i + 1);
            next.put(ranked.island(), ranked);
            list.add(ranked);
        }
        index = Map.copyOf(next);
        ranks = List.copyOf(list);
    }

    @Override
    public Rank rank(UUID id) {
        var rank = index.get(id);
        long level = score(id, configSupplier.get());
        return rank == null || rank.level() != level ? new Rank(id, level, 0) : rank;
    }

    @Override
    public List<Rank> top(int count) {
        var snapshot = ranks;
        return snapshot.subList(0, Math.clamp(count, 0, snapshot.size()));
    }

    @Override public String id() { return "sky_growth"; }
    @Override public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) { return null; }

    @Override
    public int quotaCap(RegionIdentity region, String key) {
        if (!"island".equals(region.scope()) || MODIFIER_ONLY.contains(key)) return -1;
        var node = configSupplier.get().nodes().find(key);
        if (node == null) return -1;
        if ("size".equals(key)) {
            Island island = sky.island(UUID.fromString(region.regionId()));
            return island == null ? -1 : island.area().sizeChunks();
        }
        IslandTiers snap = levelsByIdStr.get(region.regionId());
        int tier = snap == null ? 0 : snap.tiers().getInt(key);
        if ("island_fly".equals(key)) return tier > 0 ? 1 : 0;
        return Math.toIntExact(node.base() + node.step() * tier);
    }

    @Override
    public long bonus(UUID island, String key) {
        if (!"bank_capacity_minor".equals(key)) return 0L;
        var node = configSupplier.get().bankCapacityNode();
        return node != null ? node.step() * level(island, key) : 0L;
    }

    @Override
    public double factor(UUID island, String key) {
        if (!"machine_boost".equals(key)) return 1.0;
        var node = configSupplier.get().machineBoostNode();
        return node != null ? 1.0 + node.step() * level(island, key) / 100.0 : 1.0;
    }
}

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class Growth implements IslandGrowthService, RegionQuotaProvider, IslandModifierService.Provider {
    private static final Logger LOG = LoggerFactory.getLogger(Growth.class);
    private static final Set<String> MODIFIER_ONLY = Set.of("bank_capacity_minor", "machine_boost");
    private static final Comparator<Rank> RANK_ORDER =
            Comparator.comparingLong(Rank::level).reversed().thenComparing(Rank::island);

    private record IslandTiers(Object2IntMap<String> tiers, long cachedScore, long scoreEpoch) {}

    private final Map<UUID, IslandTiers> levels = new ConcurrentHashMap<>();
    private final Map<String, IslandTiers> levelsByIdStr = new ConcurrentHashMap<>();
    private final Supplier<UpgradeNode.Config> configSupplier;
    private final SkyService sky;
    private final SharedDatabaseRegistry.Handle db;
    private final KeyedCoalescer<String> coalescer;
    private final String table;
    private volatile List<Rank> ranks = List.of();
    private volatile Map<UUID, Rank> index = Map.of();

    Growth(SkyService sky, SharedDatabaseRegistry.Handle db, Supplier<UpgradeNode.Config> configSupplier, AetherScheduler scheduler) {
        this.sky = sky;
        this.db = db;
        this.configSupplier = configSupplier;
        this.coalescer = scheduler.asyncCoalescer(1500L, KeyedCoalescer.Mode.DEBOUNCE_TRAILING);
        table = db.table("sky_island_upgrades");
        db.pool().migrate("sky_growth", List.of(new SchemaMigration(1, "Upgrade progress", List.of(
                "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,node_id VARCHAR(64) NOT NULL,tier INT NOT NULL,"
                        + "PRIMARY KEY(island_id,node_id),FOREIGN KEY(island_id) REFERENCES "
                        + db.table("sky_islands") + "(id) ON DELETE CASCADE)"))));
    }

    AetherRegistry<UpgradeNode> tree() { return configSupplier.get().nodes(); }

    void load(SqlSession s) {
        UpgradeNode.Config cfg = configSupplier.get();
        s.forEachRow("SELECT island_id,node_id,tier FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            UUID id = UUID.fromString(row.getString(1));
            int tier = row.getInt(3);
            String node = row.getString(2);
            putTier(id, row.getString(1), node, tier, cfg);
        });
    }

    void scheduleRebuild() {
        coalescer.submit("ranks", this::rebuild);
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
        if (level(island.id(), node.id()) != next - 1) return CompletableFuture.failedFuture(new SkyProblem("errors.stale"));
        if ("size".equals(node.id())) {
            return sky.load(island.id()).thenCompose(latest -> {
                if (!latest.equals(island)) return CompletableFuture.failedFuture(new SkyProblem("errors.stale"));
                return sky.allowedAsync(island.id(), actor, "upgrade").thenCompose(ok -> {
                    if (!ok) return CompletableFuture.failedFuture(new SkyProblem("errors.denied", "upgrade"));
                    return sky.spend(actor, island.id(), node.price(next), "upgrade/size",
                            () -> db.pool().writeVoidAsync(s -> persist(s, island.id(), node.id(), next))
                                    .thenCompose(v -> sky.resize(island.id(), size, actor)
                                            .exceptionallyCompose(ex -> revertTier(island.id(), node.id(), next)
                                                    .thenCompose(ignored -> CompletableFuture.failedFuture(ex)))));
                });
            }).thenApply(updated -> finishPurchase(updated, actor, node.id(), next));
        }
        return sky.exclusive(island, actor, "upgrade", () -> sky.spend(actor, island.id(), node.price(next),
                        "upgrade/" + node.id(), () -> db.pool().writeVoidAsync(s -> persist(s, island.id(), node.id(), next))))
                .thenApply(v -> finishPurchase(island, actor, node.id(), next));
    }

    private Island finishPurchase(Island updated, UUID actor, String nodeId, int next) {
        setLevel(updated.id(), nodeId, next);
        scheduleRebuild();
        sky.changed(updated, SkyEvents.Changed.Kind.GROWTH, actor);
        return updated;
    }

    private CompletableFuture<Void> revertTier(UUID id, String node, int failedNext) {
        return db.pool().writeVoidAsync(s -> {
            if (failedNext == 1) {
                s.update("DELETE FROM " + table + " WHERE island_id=? AND node_id=? AND tier=1",
                        p -> p.setString(1, id.toString()).setString(2, node));
            } else {
                s.update("UPDATE " + table + " SET tier=? WHERE island_id=? AND node_id=? AND tier=?",
                        p -> p.setInt(1, failedNext - 1).setString(2, id.toString()).setString(3, node).setInt(4, failedNext));
            }
        }).exceptionally(ex -> {
            LOG.error("Failed to roll back upgrade tier {}={} for {}", node, failedNext, id, ex);
            return null;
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

    void change(SkyEvents.Changed event) {
        UUID id = event.island().id();
        switch (event.kind()) {
            case PURGE -> {
                removeIsland(id);
                scheduleRebuild();
            }
            case RESET -> {
                if (!configSupplier.get().resetKeepsUpgrades()) {
                    removeIsland(id);
                    db.pool().writeVoidAsync(s -> s.update("DELETE FROM " + table + " WHERE island_id=?",
                            p -> p.setString(1, id.toString()))).exceptionally(ex -> {
                        LOG.error("Failed to reset upgrades for {}", id, ex);
                        return null;
                    });
                    scheduleRebuild();
                }
            }
            case CREATE, DELETE, RESTORE -> scheduleRebuild();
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

    synchronized void rebuild() {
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
        return rank == null ? new Rank(id, score(id, configSupplier.get()), 0) : rank;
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

package com.aether.sky.addon.growth;

import com.aether.core.db.DatabasePool;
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
import net.kyori.adventure.key.Key;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class Growth implements IslandGrowthService, RegionQuotaProvider, IslandModifierService.Provider {
    private static final Set<String> MODIFIER_ONLY = Set.of("bank_capacity_minor", "machine_boost");
    private static final Comparator<Rank> RANK_ORDER =
            Comparator.comparingLong(Rank::level).reversed().thenComparing(Rank::island);

    private record IslandTiers(Object2IntMap<String> tiers, long cachedScore, long scoreEpoch) {}

    private final Map<UUID, IslandTiers> levels = new ConcurrentHashMap<>();
    private final Map<String, Object2IntMap<String>> levelsByIdStr = new ConcurrentHashMap<>();
    private final Supplier<UpgradeNode.Config> configSupplier;
    private final SkyService sky;
    private final Consumer<Runnable> rebuildScheduler;
    private final DatabasePool database;
    private final String table;
    private record Rankings(List<Rank> ordered, Map<UUID, Rank> index) {}
    private volatile Rankings rankings = new Rankings(List.of(), Map.of());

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
        database = db.pool();
        table = db.table("sky_island_upgrades");
        db.pool().migrate("sky_growth", List.of(new SchemaMigration(1, "Upgrade progress", List.of(
                "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL,node_id VARCHAR(64) NOT NULL,tier INT NOT NULL,"
                        + "PRIMARY KEY(island_id,node_id),FOREIGN KEY(island_id) REFERENCES "
                        + db.table("sky_islands") + "(id) ON DELETE CASCADE)"))));
    }

    AetherRegistry<UpgradeNode> tree() { return configSupplier.get().nodes(); }

    void load(SqlSession s) {
        // Build once per island. Do not publish a succession of partial trees for every purchased tier.
        Map<String, Object2IntOpenHashMap<String>> groups = new HashMap<>();
        s.forEachRow("SELECT island_id,node_id,tier FROM " + table, SqlSession.ParamBinder.NONE, row -> {
            var tiers = groups.computeIfAbsent(row.getString(1), ignored -> new Object2IntOpenHashMap<>(4));
            tiers.put(row.getString(2), row.getInt(3));
        });
        var cfg = configSupplier.get();
        levels.clear();
        levelsByIdStr.clear();
        groups.forEach((key, tiers) -> {
            var entry = snapshot(tiers, cfg);
            levels.put(UUID.fromString(key), entry);
            levelsByIdStr.put(key, entry.tiers());
        });
    }

    private static IslandTiers snapshot(Object2IntMap<String> tiers, UpgradeNode.Config cfg) {
        return new IslandTiers(Object2IntMaps.unmodifiable(tiers), computeScore(tiers, cfg), cfg.epoch());
    }

    void scheduleRebuild() {
        rebuildScheduler.accept(this::rebuild);
    }

    private Object2IntMap<String> tiers(UUID id) {
        var entry = levels.get(id);
        return entry == null ? Object2IntMaps.emptyMap() : entry.tiers();
    }

    int level(UUID id, String key) { return tiers(id).getInt(key); }

    private void setLevel(UUID id, String key, int tier) {
        var cfg = configSupplier.get();
        IslandTiers updated = levels.compute(id, (k, existing) -> {
            Object2IntOpenHashMap<String> copy = existing == null
                    ? new Object2IntOpenHashMap<>()
                    : new Object2IntOpenHashMap<>(existing.tiers());
            if (tier == 0) copy.removeInt(key);
            else copy.put(key, tier);
            if (copy.isEmpty()) return null;
            return snapshot(copy, cfg);
        });
        if (updated == null) levelsByIdStr.remove(id.toString());
        else levelsByIdStr.put(id.toString(), updated.tiers());
    }

    private void removeIsland(UUID id) {
        levels.remove(id);
        levelsByIdStr.remove(id.toString());
    }

    CompletableFuture<Island> purchase(Island island, UUID actor, UpgradeNode node, int next, BooleanSupplier authorized) {
        UUID id = island.id();
        String key = node.id();
        if (tree().find(key) != node || level(id, key) != next - 1 || !authorized.getAsBoolean()) throw new SkyProblem("errors.stale");
        int size = "size".equals(key) ? targetSize(island, node, next) : island.area().sizeChunks();
        SqlSession.SqlVoidWork write = session -> {
            if (tree().find(key) != node || level(id, key) != next - 1 || !authorized.getAsBoolean()) throw new SkyProblem("errors.stale");
            for (String required : node.requires()) {
                if (level(id, required) == 0) throw new SkyProblem("errors.stale");
            }
            persist(session, id, key, next - 1, next);
        };
        Runnable committed = () -> setLevel(id, key, next);
        CompletableFuture<Island> purchase = size > island.area().sizeChunks()
                ? sky.expand(island, actor, size, node.price(next), write, committed)
                : sky.exclusive(island, actor, "upgrade", () ->
                        sky.purchase(actor, island, node.price(next), "upgrade/" + key, write).thenRun(committed).thenApply(v -> island));
        return purchase.thenApply(updated -> {
            scheduleRebuild();
            sky.changed(null, updated, SkyEvents.Changed.Kind.GROWTH, actor);
            return updated;
        });
    }

    private void persist(SqlSession s, UUID id, String node, int previous, int next) {
        int written;
        if (next == previous) return;
        if (next == 0) {
            written = s.update("DELETE FROM " + table + " WHERE island_id=? AND node_id=? AND tier=?",
                    p -> p.setString(1, id.toString()).setString(2, node).setInt(3, previous));
        } else if (previous == 0) {
            written = s.update("INSERT INTO " + table + "(island_id,node_id,tier) VALUES(?,?,?)",
                    p -> p.setString(1, id.toString()).setString(2, node).setInt(3, next));
        } else {
            written = s.update("UPDATE " + table + " SET tier=? WHERE island_id=? AND node_id=? AND tier=?",
                    p -> p.setInt(1, next).setString(2, id.toString()).setString(3, node).setInt(4, previous));
        }
        if (written != 1) throw new SkyProblem("errors.stale");
    }

    private int sizeBase(UpgradeNode node) {
        if (node.base() > 0) return node.base();
        var profile = sky.profile();
        if (profile == null) throw new SkyProblem("loading");
        return profile.grid().initial();
    }

    int effectiveLimit(Island island, UpgradeNode node) {
        if (!"size".equals(node.id())) return node.limit();
        long room = (long) island.area().maxSizeChunks() - sizeBase(node);
        return Math.clamp(room / node.step(), 0, node.limit());
    }

    // Target an absolute entitlement. Restoring an old tier never adds its area twice.
    int targetSize(Island island, UpgradeNode node, int next) {
        var area = island.area();
        long target = sizeBase(node) + node.step() * next;
        if (target > area.maxSizeChunks()) throw new SkyProblem("addons.limit");
        return Math.max(area.sizeChunks(), Math.toIntExact(target));
    }

    Supplier<CompletableFuture<Island>> adjust(Island island, @Nullable UUID actor, @Nullable String raw, int next) {
        var id = island.id();
        var tree = tree();
        var node = nodeForAdjustment(tree, raw);
        var key = node == null ? null : node.id();
        var snapshot = tiers(id);
        int previous = key == null ? 0 : snapshot.getInt(key);
        int size = checkAdjustment(island, node, previous, next);
        SqlSession.SqlVoidWork write = s -> {
            if (tree() != tree || tiers(id) != snapshot) throw new SkyProblem("errors.stale");
            if (key == null) clear(s, id);
            else persist(s, id, key, previous, next);
        };
        Runnable publish = () -> {
            if (key == null) removeIsland(id);
            else setLevel(id, key, next);
        };
        return () -> {
            var mutation = size > island.area().sizeChunks()
                    ? sky.expandSystem(island, actor, size, write, publish)
                    : sky.exclusiveSystem(island, () -> database.writeVoidAsync(write).thenRun(publish).thenApply(v -> island));
            return mutation.thenApply(updated -> {
                scheduleRebuild();
                sky.changed(null, updated, SkyEvents.Changed.Kind.GROWTH, actor);
                String detail = key == null ? "all" : key + " " + previous + " -> " + next;
                sky.audit().recordCustom(id, actor, island.owner(), Key.key("growth", next == 0 ? "reset" : "set"), detail);
                return updated;
            });
        };
    }

    private static @Nullable UpgradeNode nodeForAdjustment(AetherRegistry<UpgradeNode> tree, @Nullable String raw) {
        if (raw == null) return null;
        var node = tree.find(raw);
        if (node == null) throw new SkyProblem("errors.invalid");
        return node;
    }

    private int checkAdjustment(Island island, @Nullable UpgradeNode node, int previous, int next) {
        if (node == null) {
            if (next != 0) throw new SkyProblem("errors.invalid");
        } else {
            validateChange(island.id(), node, next);
            if ("size".equals(node.id()) && next > previous) return targetSize(island, node, next);
        }
        return island.area().sizeChunks();
    }

    private void validateChange(UUID id, UpgradeNode node, int next) {
        if (next < 0 || next > node.limit()) throw new SkyProblem("addons.limit");
        if (next > 0) {
            for (String required : node.requires()) {
                if (level(id, required) == 0) throw new SkyProblem("addons.prerequisite", required);
            }
        } else {
            for (UpgradeNode other : tree().values()) {
                if (other.requires().contains(node.id()) && level(id, other.id()) > 0) {
                    throw new SkyProblem("addons.growth-dependent", other.id());
                }
            }
        }
    }

    private void clear(SqlSession s, UUID id) {
        s.update("DELETE FROM " + table + " WHERE island_id=?", p -> p.setString(1, id.toString()));
    }

    SkyService.@Nullable ResetChange reset(Island island) {
        if (configSupplier.get().resetKeepsUpgrades()) return null;
        UUID id = island.id();
        return new SkyService.ResetChange(s -> clear(s, id), () -> removeIsland(id), level(id, "size") > 0);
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
        for (var node : cfg.nodes().values()) result += (long) node.activeTier(tiers.getInt(node.id())) * node.points();
        return result;
    }

    private long score(UUID island, UpgradeNode.Config cfg, boolean rebuilding) {
        IslandTiers snap = levels.get(island);
        if (snap == null) return 0L;
        if (snap.scoreEpoch() == cfg.epoch()) return snap.cachedScore();
        long computed = computeScore(snap.tiers(), cfg);
        if (rebuilding) {
            IslandTiers refreshed = new IslandTiers(snap.tiers(), computed, cfg.epoch());
            levels.computeIfPresent(island, (id, current) -> current == snap ? refreshed : current);
        }
        return computed;
    }

    synchronized void rebuild() {
        UpgradeNode.Config cfg = configSupplier.get();
        var islands = sky.islands();
        List<Rank> ordered = new ArrayList<>(islands.size());
        for (Island island : islands) ordered.add(new Rank(island.id(), score(island.id(), cfg, true), 0));
        ordered.sort(RANK_ORDER);
        var next = new LinkedHashMap<UUID, Rank>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            Rank row = ordered.get(i);
            Rank ranked = new Rank(row.island(), row.level(), i + 1);
            next.put(ranked.island(), ranked);
            ordered.set(i, ranked);
        }
        rankings = new Rankings(List.copyOf(ordered), Map.copyOf(next));
    }

    @Override
    public Rank rank(UUID id) {
        var rank = rankings.index().get(id);
        long level = score(id, configSupplier.get(), false);
        return rank == null || rank.level() != level ? new Rank(id, level, 0) : rank;
    }

    @Override
    public List<Rank> top(int count) {
        var snapshot = rankings.ordered();
        return snapshot.subList(0, Math.clamp(count, 0, snapshot.size()));
    }

    @Override public String id() { return "sky_growth"; }
    @Override public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) { return null; }

    @Override
    public int quotaCap(RegionIdentity region, String key) {
        if (!"island".equals(region.scope())) return -1;
        var node = configSupplier.get().nodes().find(key);
        if (node == null || MODIFIER_ONLY.contains(node.id())) return -1;
        if ("size".equals(node.id())) {
            Island island = sky.island(UUID.fromString(region.regionId()));
            return island == null ? -1 : island.area().sizeChunks();
        }
        var snap = levelsByIdStr.get(region.regionId());
        int tier = snap == null ? 0 : node.activeTier(snap.getInt(node.id()));
        if ("island_fly".equals(node.id())) return tier > 0 ? 1 : 0;
        return Math.toIntExact(node.base() + node.step() * tier);
    }

    @Override
    public long bonus(UUID island, String key) {
        if (!"bank_capacity_minor".equals(key)) return 0L;
        var node = configSupplier.get().bankCapacityNode();
        return node != null ? node.step() * node.activeTier(level(island, key)) : 0L;
    }

    @Override
    public double factor(UUID island, String key) {
        if (!"machine_boost".equals(key)) return 1.0;
        var node = configSupplier.get().machineBoostNode();
        return node != null ? 1.0 + node.step() * node.activeTier(level(island, key)) / 100.0 : 1.0;
    }
}

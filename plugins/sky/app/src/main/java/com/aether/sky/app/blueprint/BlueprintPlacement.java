package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.WorldEditEngine.ColumnBiome;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile.Dimension;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.snapshot.IslandSnapshots;
import com.aether.sky.app.snapshot.SnapshotEntity;
import com.aether.sky.app.world.WorldDirectory;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.structure.StructureRotation;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

/** Prepares and places a template on the owning chunk regions. */
public final class BlueprintPlacement {
    record Options(StructureRotation rotation, boolean ignoreAir, boolean entities, boolean biomes) {
        static final Options INITIAL = new Options(StructureRotation.NONE, true, true, true);
    }

    private record Plan(BlockEditBatch blocks, List<ColumnBiome> biomes, Long2ObjectMap<List<SnapshotEntity>> entities) {}
    /** Owns the exact template inputs and resolved edits validated before eviction. */
    public static final class Prepared {
        private final Blueprint blueprint;
        private final UUID island;
        private final UUID owner;
        private final Island.Area area;
        private final boolean lazy;
        private final Map<UUID, Plan> plans;

        private Prepared(Blueprint blueprint, IslandData data, boolean lazy, Map<UUID, Plan> plans) {
            this.blueprint = blueprint;
            this.island = data.id();
            this.owner = data.owner();
            this.area = data.area();
            this.lazy = lazy;
            this.plans = Map.copyOf(plans);
        }

        public Blueprint blueprint() { return blueprint; }

        private void validate(IslandData data, boolean lazy) {
            if (this.lazy != lazy || !island.equals(data.id()) || !owner.equals(data.owner())
                    || !area.equals(data.area()) || !blueprint.id().equals(data.blueprint())) {
                throw new SkyProblem("errors.stale");
            }
        }

        private Plan forWorld(World world) {
            var plan = plans.get(world.getUID());
            if (plan == null) throw new SkyProblem("errors.stale");
            return plan;
        }
    }

    private final AetherPlugin plugin;
    private final WorldDirectory worlds;
    private final BlueprintCatalog catalog;
    private final IslandSnapshots snapshots;
    private final BackgroundIoExecutor disk;

    public BlueprintPlacement(AetherPlugin plugin, WorldDirectory worlds, BlueprintCatalog catalog, IslandSnapshots snapshots) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.catalog = catalog;
        this.snapshots = snapshots;
        disk = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
    }

    /** Validates all initially materialized dimensions before any charge, eviction or block removal. */
    public CompletableFuture<Prepared> preflight(IslandData sample, Blueprint requested, boolean lazy) {
        return check(sample, requested, lazy).exceptionallyCompose(error -> {
            var cause = error instanceof CompletionException ? error.getCause() : error;
            var fallback = catalog.primary();
            if (fallback.id().equals(requested.id()) || cause instanceof CancellationException
                    || cause instanceof RejectedExecutionException || cause instanceof Error) {
                return CompletableFuture.failedFuture(error);
            }
            plugin.getSLF4JLogger().warn("Could not prepare {} for island {}, validating {}",
                    requested.id(), sample.id(), fallback.id(), error);
            return check(sample, fallback, lazy);
        });
    }

    private CompletableFuture<Prepared> check(IslandData sample, Blueprint b, boolean lazy) {
        Map<UUID, Plan> plans = new HashMap<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (World world : worlds.all()) {
            var dim = dimension(world);
            if (lazy && dim.environment() != World.Environment.NORMAL) continue;
            chain = chain.thenCompose(v -> prepare(sample, b, world, dim)
                    .thenAccept(plan -> plans.put(world.getUID(), plan)));
        }
        return chain.thenApply(v -> new Prepared(b, sample, lazy, plans));
    }

    private CompletableFuture<Plan> prepare(IslandData data, Blueprint b, World world, Dimension dim) {
        return geometry(data, b, world, dim).thenApplyAsync(g -> plan(g, Options.INITIAL, world, true), disk);
    }

    public CompletableFuture<Void> pasteInitial(IslandData data, boolean lazy, @Nullable Prepared prepared) {
        if (prepared != null) prepared.validate(data, lazy);
        var chain = paste(data, worlds.byEnvironment(World.Environment.NORMAL), prepared);
        if (!lazy) {
            for (World world : worlds.all()) {
                if (dimension(world).environment() != World.Environment.NORMAL) {
                    chain = chain.thenCompose(v -> paste(data, world, prepared));
                }
            }
        }
        return chain;
    }

    public CompletableFuture<Void> paste(IslandData data, World world) {
        return paste(data, world, null);
    }

    private CompletableFuture<Void> paste(IslandData data, World world, @Nullable Prepared prepared) {
        var blueprint = prepared == null ? catalog.require(data.blueprint()) : prepared.blueprint();
        var dim = dimension(world);
        var planned = prepared == null ? prepare(data, blueprint, world, dim)
                : CompletableFuture.completedFuture(prepared.forWorld(world));
        return planned.thenCompose(plan -> apply(world, plan).thenCompose(v -> {
            var biome = blueprint.biomes().get(dim.environment());
            if (!plan.biomes.isEmpty() || biome == null || biome.equals(dim.biome())) {
                return CompletableFuture.completedFuture(null);
            }
            return plugin.get(WorldEditEngine.class).fillBiomes(
                    world, plan.blocks.chunkKeys(), biome, WorldEditEngine.BiomeFillOptions.DEFAULT);
        })).thenRun(() -> {
            String dims = data.meta().getOrDefault("dimensions", "");
            data.meta().put("dimensions", dims + "|" + dim.environment().name() + "|");
            if (dim.environment() == World.Environment.NORMAL) {
                data.homes().put("main", IslandSpot.at(spawn(data.area(), world, blueprint.placement())));
            }
        });
    }

    private Dimension dimension(World world) {
        return Objects.requireNonNull(worlds.dimension(world), () -> "Unbound world " + world.getName());
    }

    private CompletableFuture<BlueprintGeometry> geometry(IslandData data, Blueprint b, World world, Dimension dim) {
        return catalog.template(b.id(), dim.environment()).thenCompose(template -> {
            BlueprintGeometry.checkSize(template);
            var signs = template.blockEntityCount() == 0 ? CompletableFuture.completedFuture(template)
                    : signText(template, data.owner(), data.id(), null);
            return signs.thenApplyAsync(source -> {
                var area = data.area();
                var placement = b.placement();
                spawn(area, world, placement);
                var target = new BlueprintGeometry.Point(area.anchorX(), area.baseY(), area.anchorZ());
                var limit = limit(area, world, placement.clipStructuresToIslandBounds());
                return BlueprintGeometry.fit(source, target, limit, placement.detectBedrockAnchor());
            }, disk);
        });
    }

    private CompletableFuture<ChunkTemplate> signText(ChunkTemplate template, UUID owner, UUID island, @Nullable String player) {
        return ownerName(owner).thenApplyAsync(resolved -> {
            String name = Objects.requireNonNullElse(resolved, owner.toString());
            var tokens = new BlueprintTokens(name, player == null ? name : player, island.toString());
            return template.withSignText(tokens::sign);
        }, disk);
    }

    private static BlueprintGeometry.Limit limit(Island.@Nullable Area area, World world, boolean clip) {
        return new BlueprintGeometry.Limit(area, world.getMinHeight(), world.getMaxHeight() - 1, clip);
    }

    CompletableFuture<Void> manual(String id, Location at, String player, Options options) {
        var b = catalog.require(id);
        var world = Objects.requireNonNull(at.getWorld());
        var island = catalog.sky().at(world.getUID(), at.getBlockX(), at.getBlockZ());
        if (worlds.managed(world) && island == null) throw new SkyProblem("errors.bounds");
        var target = new BlueprintGeometry.Point(at.getBlockX(), at.getBlockY(), at.getBlockZ());
        var area = island == null ? null : island.area();
        var bounds = limit(area, world, area != null && b.placement().clipStructuresToIslandBounds());
        return catalog.template(id, World.Environment.NORMAL).thenCompose(template -> {
            BlueprintGeometry.checkSize(template);
            if (template.blockEntityCount() == 0) return CompletableFuture.completedFuture(template);
            if (island != null) return signText(template, island.owner(), island.id(), player);
            var tokens = new BlueprintTokens(player, player, "");
            return CompletableFuture.supplyAsync(() -> template.withSignText(tokens::sign), disk);
        }).thenApplyAsync(t -> {
            var rotated = t.rotate(options.rotation());
            return plan(BlueprintGeometry.fit(rotated, target, bounds, false), options, world, false);
        }, disk).thenCompose(plan -> island == null ? apply(world, plan)
                : catalog.sky().exclusiveSystem(island, () -> apply(world, plan)));
    }

    private static Plan plan(BlueprintGeometry g, Options options, World world, boolean requireBlocks) {
        var blocks = g.batch(options.ignoreAir);
        if (requireBlocks && blocks.isEmpty()) throw new SkyProblem("errors.empty");
        var plan = new Plan(blocks, options.biomes ? BlueprintLayers.biomes(g, world) : List.of(),
                options.entities ? BlueprintLayers.entities(g, world) : Long2ObjectMaps.emptyMap());
        if (blocks.isEmpty() && plan.biomes.isEmpty() && plan.entities.isEmpty()) throw new SkyProblem("errors.empty");
        return plan;
    }

    private CompletableFuture<Void> apply(World world, Plan plan) {
        int expected = plan.biomes.isEmpty() ? plan.blocks.chunkCount() : plan.biomes.size();
        return plugin.get(WorldEditEngine.class)
                .applyBatchWithBiomes(world, plan.blocks, plan.biomes, WorldEditEngine.PasteOptions.ISLAND_PASTE)
                .thenCompose(result -> {
                    if (result.chunksTouched() != expected) throw new SkyProblem("errors.paste");
                    CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
                    for (var entry : plan.entities.long2ObjectEntrySet()) {
                        int cx = PackedPos.chunkX(entry.getLongKey()), cz = PackedPos.chunkZ(entry.getLongKey());
                        chain = chain.thenCompose(v -> snapshots.placeEntities(world, cx, cz, entry.getValue()));
                    }
                    return chain;
                });
    }

    private CompletableFuture<@Nullable String> ownerName(UUID owner) {
        return catalog.sky().resolvePlayerName(owner).exceptionally(error -> {
            plugin.getSLF4JLogger().warn("Cannot load blueprint owner {}", owner, error);
            return null;
        });
    }

    /** Dispatches optional effects only after the island transaction is durably committed. */
    public void committed(IslandData saved, Blueprint blueprint) {
        var commands = blueprint.placement().postPasteCommands();
        if (commands.isEmpty()) return;
        var owner = saved.owner();
        var spot = saved.homes().get("main");
        ownerName(owner).thenAccept(resolved -> {
            String name = Objects.requireNonNullElse(resolved, owner.toString());
            var tokens = new BlueprintTokens(name, name, saved.id().toString());
            tokens.execute(plugin, owner, spot, commands, resolved != null);
        }).whenComplete((v, error) -> {
            if (error != null) plugin.getSLF4JLogger().warn("Cannot queue post-paste commands for {}", saved.id(), error);
        });
    }

    public Location spawn(Island island, World world) {
        return spawn(island.area(), world, catalog.forReset(island.blueprint()).placement());
    }

    private static Location spawn(Island.Area area, World world, Placement settings) {
        var offset = settings.spawn();
        var p = new Location(world, area.anchorX() + 0.5 + offset.x(), area.baseY() + offset.y(),
                area.anchorZ() + 0.5 + offset.z(), offset.yaw(), offset.pitch());
        if (!area.contains(p.getBlockX(), p.getBlockZ()) || p.getBlockY() < world.getMinHeight()
                || p.getBlockY() >= world.getMaxHeight()) throw new SkyProblem("errors.bounds");
        return p;
    }
}

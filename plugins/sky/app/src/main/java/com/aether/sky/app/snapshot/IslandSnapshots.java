package com.aether.sky.app.snapshot;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkOccupancyScanner.EntityMode;
import com.aether.engine.world.ChunkOccupancyScanner.ScanRequest;
import com.aether.engine.world.ChunkOccupancyScanner;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.snapshot.SnapshotCodec.Saved;
import com.aether.sky.app.snapshot.SnapshotPlan.Column;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Captures and restores island block, entity and home snapshots. */
public final class IslandSnapshots {
    /** Snapshot summary for the island history view. */
    public record SnapshotMeta(String id, long createdMillis, int chunkCount) {}

    private static final AtomicInteger SEQ = new AtomicInteger();
    private final AetherPlugin plugin;
    private final WorldDirectory worlds;
    private final Supplier<SkyConfig> config;
    private final Path root;
    private final BackgroundIoExecutor disk;
    private final WorldEditEngine edits;
    private final ChunkOccupancyScanner scanner;
    private final Set<UUID> restoring = ConcurrentHashMap.newKeySet();

    public boolean restoring(org.bukkit.entity.Entity entity) { return !restoring.isEmpty() && restoring.contains(entity.getUniqueId()); }

    /** Loads and places one blueprint column. Rejected entity spawns fail the owning paste transaction. */
    public CompletableFuture<Void> placeEntities(World world, int cx, int cz, List<SnapshotEntity> entities) {
        return placeEntities(world, cx, cz, entities, true);
    }

    private CompletableFuture<Void> placeEntities(World world, int cx, int cz, List<SnapshotEntity> entities,
                                                   boolean blueprint) {
        return world.getChunkAtAsync(cx, cz, blueprint).thenCompose(chunk ->
                plugin.scheduler().supplyAtChunk(world, cx, cz, () -> {
                    if (chunk == null || !world.isChunkLoaded(cx, cz)) throw new SkyProblem("errors.chunk", cx, cz);
                    boolean ticket = world.addPluginChunkTicket(cx, cz, plugin);
                    try {
                        for (var entity : entities) entity.spawn(world, restoring, blueprint);
                        return null;
                    } finally {
                        if (ticket) world.removePluginChunkTicket(cx, cz, plugin);
                    }
                }));
    }

    public IslandSnapshots(AetherPlugin plugin, WorldDirectory worlds, Supplier<SkyConfig> config) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.config = config;
        root = plugin.getDataPath().resolve("snapshots");
        disk = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        edits = plugin.get(WorldEditEngine.class);
        scanner = plugin.get(ChunkOccupancyScanner.class);
    }

    public CompletableFuture<List<SnapshotMeta>> listMeta(UUID id) {
        return disk.supply(() -> {
            Path parent = root.resolve(id.toString());
            List<SnapshotMeta> out = new ArrayList<>();
            for (String name : listed(id)) {
                int dash = name.indexOf('-');
                long ts = Long.parseLong(dash > 0 ? name.substring(0, dash) : name);
                out.add(new SnapshotMeta(name, ts, countChunks(parent.resolve(name), name)));
            }
            return out;
        });
    }

    private static int countChunks(Path dir, String name) {
        try (var files = Files.list(dir)) {
            return (int) files.map(p -> p.getFileName().toString())
                    .filter(fn -> fn.endsWith(".bin") && !"manifest.bin".equals(fn)).count();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to count snapshot chunks for " + name, ex);
        }
    }

    private List<String> listed(UUID id) {
        Path path = root.resolve(id.toString());
        if (!Files.isDirectory(path)) return List.of();
        try (var entries = Files.list(path)) {
            return entries.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(p.resolve("manifest.bin")))
                    .map(p -> p.getFileName().toString()).filter(n -> validName(n))
                    .sorted(IslandSnapshots::compareSnapshotNames).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static int compareSnapshotNames(String a, String b) {
        int da = a.indexOf('-'), db = b.indexOf('-');
        int cmp = Long.compare(Long.parseLong(db > 0 ? b.substring(0, db) : b), Long.parseLong(da > 0 ? a.substring(0, da) : a));
        return cmp != 0 ? cmp : Integer.compare(sequence(b, db), sequence(a, da));
    }

    private static int sequence(String name, int dash) {
        if (dash < 0) return 0;
        int end = name.indexOf('-', dash + 1);
        return Integer.parseInt(name, dash + 1, end < 0 ? name.length() : end, 10);
    }

    static boolean validName(String value) {
        return value.matches("[0-9]{13}(-[0-9]{1,9}(-[\\p{L}0-9_-]{1,32})?)?");
    }

    public CompletableFuture<Void> delete(UUID id, String name) {
        return disk.run(() -> {
            if (!validName(name) || !listed(id).contains(name)) throw new SkyProblem("errors.missing-snapshot");
            deleteFolder(root.resolve(id.toString()).resolve(name));
        });
    }

    public CompletableFuture<String> capture(IslandData data) { return capture(data, ""); }

    public CompletableFuture<String> capture(IslandData data, String label) {
        String name = System.currentTimeMillis() + "-" + SEQ.incrementAndGet() + (label.isEmpty() ? "" : "-" + label);
        if (!validName(name)) throw new SkyProblem("errors.invalid");
        Path folder = root.resolve(data.id().toString()).resolve(name);
        return discoverColumns(data.area(), folder).thenCompose(columns -> {
            var plan = new SnapshotPlan(columns, data.homes(), data.blueprint(),
                    data.meta().getOrDefault("dimensions", ""), data.meta().getOrDefault("primary", "main"), name);
            CompletableFuture<Void> chain = disk.run(() -> createFolder(folder));
            for (int i = 0; i < columns.size(); i += 4) {
                int end = Math.min(columns.size(), i + 4);
                List<Column> wave = columns.subList(i, end);
                chain = chain.thenCompose(v -> {
                    CompletableFuture<?>[] tasks = new CompletableFuture<?>[wave.size()];
                    for (int j = 0; j < wave.size(); j++) tasks[j] = capture(wave.get(j));
                    return CompletableFuture.allOf(tasks);
                });
            }
            return chain.thenCompose(v -> disk.supply(() -> {
                SnapshotCodec.writeManifest(plan, folder);
                return name;
            })).whenComplete((ok, ex) -> { if (ex != null) disk.run(() -> deleteFolder(folder)); });
        });
    }

    private CompletableFuture<List<Column>> discoverColumns(Island.Area area, Path folder) {
        List<World> worlds = List.copyOf(this.worlds.all());
        if (worlds.isEmpty()) return CompletableFuture.failedFuture(new IllegalStateException("No managed sky worlds bound"));
        int minCx = area.minX() >> 4, maxCx = area.maxX() >> 4, minCz = area.minZ() >> 4, maxCz = area.maxZ() >> 4;
        boolean withEntities = config.get().features().entitySnapshots();
        EntityMode mode = withEntities ? EntityMode.PERSISTENT : EntityMode.NONE;
        Predicate<EntityType> filter = withEntities ? SnapshotEntity::eligibleType : null;
        List<Column> columns = new ArrayList<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (World world : worlds) {
            var dim = Objects.requireNonNull(this.worlds.dimension(world), () -> "Unbound world " + world.getName());
            var req = new ScanRequest(minCx, minCz, maxCx, maxCz, dim.biome(), mode, filter, 16);
            chain = chain.thenCompose(v -> scanner.scan(world, req)).thenAccept(res -> {
                for (long key : res.chunkKeys()) columns.add(new Column(world, key, folder.resolve(columns.size() + ".bin")));
            });
        }
        return chain.thenApply(v -> columns);
    }

    private static void createFolder(Path folder) {
        try {
            Files.createDirectories(folder.getParent());
            Files.createDirectory(folder);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private CompletableFuture<Void> capture(Column c) {
        int cx = c.x() >> 4, cz = c.z() >> 4;
        boolean withEntities = config.get().features().entitySnapshots();
        return c.world().getChunkAtAsync(cx, cz, false).thenCompose(chunk -> {
            if (chunk == null) throw new SkyProblem("errors.chunk", cx, cz);
            return plugin.scheduler().supplyAtChunk(c.world(), cx, cz, () -> {
                boolean ticket = c.world().addPluginChunkTicket(cx, cz, plugin);
                try {
                    if (!c.world().isChunkLoaded(cx, cz)) throw new IllegalStateException("Chunk unloaded during snapshot");
                    int y = c.world().getMinHeight();
                    var box = new ChunkRegionScanner.RegionBox(c.x(), y, c.z(), c.x() + 15, c.world().getMaxHeight() - 1, c.z() + 15);
                    var template = ChunkRegionScanner.captureRegion(c.world(), box, c.x(), y, c.z());
                    var biomes = ChunkRegionScanner.captureBiomes(c.world(), cx, cz);
                    List<SnapshotEntity> entities = withEntities ? SnapshotEntity.capture(chunk) : List.of();
                    return new Saved(template, biomes, entities);
                } finally {
                    if (ticket) c.world().removePluginChunkTicket(cx, cz, plugin);
                }
            });
        }).thenCompose(saved -> disk.run(() -> SnapshotCodec.writeColumn(c.file(), saved)));
    }

    public CompletableFuture<SnapshotPlan> prepare(Island island, @Nullable String name) {
        if (name == null || name.isBlank()) return CompletableFuture.failedFuture(new SkyProblem("errors.missing-snapshot"));
        return disk.supply(() -> {
            if (!listed(island.id()).contains(name)) throw new SkyProblem("errors.missing-snapshot");
            Path folder = root.resolve(island.id().toString()).resolve(name);
            return SnapshotCodec.readPlan(island, folder, worlds);
        });
    }

    public CompletableFuture<Void> restore(IslandData data, SnapshotPlan plan, com.aether.sky.app.storage.StorageTransactions storage) {
        data.homes().clear();
        data.homes().putAll(plan.homes);
        data.setBlueprint(plan.blueprint);
        data.meta().put("dimensions", plan.dimensions);
        data.meta().put("primary", plan.primary);
        Map<World, List<Column>> byWorld = new LinkedHashMap<>();
        for (Column c : plan.columns) byWorld.computeIfAbsent(c.world(), ignored -> new ArrayList<>()).add(c);
        Map<Column, List<SnapshotEntity>> entities = new LinkedHashMap<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var entry : byWorld.entrySet()) {
            World world = entry.getKey();
            List<Column> cols = entry.getValue();
            chain = chain.thenCompose(v -> restoreWorldBatch(world, cols, entities, storage, data.id(), plan.captured));
        }
        return chain.thenCompose(v -> restoreEntities(entities));
    }

    private CompletableFuture<Void> restoreWorldBatch(
            World world, List<Column> cols, Map<Column, List<SnapshotEntity>> entities,
            com.aether.sky.app.storage.StorageTransactions storage, UUID island, long captured
    ) {
        return disk.supply(() -> {
            List<Map.Entry<Column, Saved>> loaded = new ArrayList<>(cols.size());
            for (Column c : cols) loaded.add(Map.entry(c, SnapshotCodec.readColumn(c)));
            return loaded;
        }).thenCompose(loaded -> {
            BlockEditBatch.Builder merged = BlockEditBatch.builder();
            Map<String, org.bukkit.block.data.BlockData> sharedCache = new HashMap<>();
            List<WorldEditEngine.ColumnBiome> columnBiomes = new ArrayList<>(loaded.size());
            int minY = world.getMinHeight();
            for (var item : loaded) {
                Column c = item.getKey();
                Saved saved = item.getValue();
                if (!saved.entities().isEmpty()) entities.put(c, saved.entities());
                var blocks = saved.blocks().clearInventories((x, y, z) ->
                        storage.strip(island, world.getUID(), c.x() + x, minY + y, c.z() + z, captured));
                if (blocks != saved.blocks()) plugin.getSLF4JLogger().info("Stripped settled inventory {} {}", island, c.key());
                blocks.appendToBatch(merged, c.x(), minY, c.z(), true, sharedCache);
                columnBiomes.add(new WorldEditEngine.ColumnBiome(c.key(), saved.biomes()));
            }
            BlockEditBatch batch = merged.build();
            if (batch.isEmpty() && columnBiomes.isEmpty()) return CompletableFuture.completedFuture(null);
            return edits.applyBatchWithBiomes(world, batch, columnBiomes, WorldEditEngine.PasteOptions.ISLAND_PASTE)
                    .thenAccept(res -> {
                        if (res.chunksTouched() != columnBiomes.size()) throw new SkyProblem("errors.paste");
                    });
        });
    }

    private CompletableFuture<Void> restoreEntities(Map<Column, List<SnapshotEntity>> entities) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var entry : entities.entrySet()) {
            Column c = entry.getKey();
            int cx = c.x() >> 4, cz = c.z() >> 4;
            chain = chain.thenCompose(v -> placeEntities(c.world(), cx, cz, entry.getValue(), false));
        }
        return chain;
    }

    public CompletableFuture<Void> prune(UUID id, @Nullable String pinned) {
        return disk.run(() -> {
            Path parent = root.resolve(id.toString());
            int keep = config.get().storage().snapshotCount();
            int kept = 0;
            for (String name : listed(id)) {
                if (++kept <= keep || name.equals(pinned)) continue;
                deleteFolder(parent.resolve(name));
            }
        }).exceptionally(this::logCleanupFailure);
    }

    public CompletableFuture<Void> deleteAll(UUID id) {
        return disk.run(() -> deleteFolder(root.resolve(id.toString()))).exceptionally(this::logCleanupFailure);
    }

    private @Nullable Void logCleanupFailure(Throwable failure) {
        plugin.getSLF4JLogger().error("Failed to clean up island snapshots", failure);
        return null;
    }

    private static void deleteFolder(Path folder) {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var stream = Files.walk(folder)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}

package com.aether.sky.app;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkOccupancyScanner;
import com.aether.engine.world.ChunkOccupancyScanner.EntityMode;
import com.aether.engine.world.ChunkOccupancyScanner.ScanRequest;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.EntityType;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.zip.CRC32;

final class IslandSnapshots {
    private static final class CrcBuffer extends ByteArrayOutputStream {
        byte[] raw() { return buf; }
        int length() { return count; }
    }
    record Column(World world, long key, Path file) {
        int x() { return PackedPos.chunkX(key) << 4; }
        int z() { return PackedPos.chunkZ(key) << 4; }
    }
    record Saved(ChunkTemplate blocks, Biome[] biomes, List<SnapshotEntity> entities) {}
    record Plan(String name, List<Column> columns, byte[] homes, String blueprint, String dimensions, String primary) {}
    record SnapshotMeta(String id, long createdMillis, int chunkCount) {}

    private static final int MAGIC = 0x534E5031;
    private static final AtomicInteger SEQ = new AtomicInteger();
    private final SkyRuntime sky;
    private final Path root;
    private final BackgroundIoExecutor disk;
    private final WorldEditEngine edits;
    private final ChunkOccupancyScanner scanner;
    private final Set<UUID> restoring = ConcurrentHashMap.newKeySet();

    boolean restoring(org.bukkit.entity.Entity entity) { return restoring.contains(entity.getUniqueId()); }

    IslandSnapshots(SkyRuntime sky) {
        this.sky = sky;
        root = sky.plugin.getDataPath().resolve("snapshots");
        disk = sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        edits = sky.plugin.get(WorldEditEngine.class);
        scanner = sky.plugin.get(ChunkOccupancyScanner.class);
    }

    CompletableFuture<List<SnapshotMeta>> listMeta(UUID id) {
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
                    .map(p -> p.getFileName().toString()).filter(n -> n.matches("[0-9]{13}(-[0-9]{1,6})?"))
                    .sorted(IslandSnapshots::compareSnapshotNames).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static int compareSnapshotNames(String a, String b) {
        int da = a.indexOf('-'), db = b.indexOf('-');
        int cmp = Long.compare(Long.parseLong(db > 0 ? b.substring(0, db) : b), Long.parseLong(da > 0 ? a.substring(0, da) : a));
        return cmp != 0 ? cmp : Integer.compare(db > 0 ? Integer.parseInt(b.substring(db + 1)) : 0, da > 0 ? Integer.parseInt(a.substring(da + 1)) : 0);
    }

    CompletableFuture<String> capture(IslandData data) {
        String name = System.currentTimeMillis() + "-" + SEQ.incrementAndGet();
        Path folder = root.resolve(data.id.toString()).resolve(name);
        return discoverColumns(data.area, folder).thenCompose(columns -> {
            var plan = new Plan(name, columns, IslandBinary.homes(data.homes), data.blueprint,
                    data.meta.getOrDefault("dimensions", ""), data.meta.getOrDefault("primary", "main"));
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
                manifest(plan, folder);
                return name;
            })).whenComplete((ok, ex) -> { if (ex != null) disk.run(() -> deleteFolder(folder)); });
        });
    }

    private CompletableFuture<List<Column>> discoverColumns(Island.Area area, Path folder) {
        List<World> worlds = List.copyOf(sky.skyWorlds.all());
        if (worlds.isEmpty()) return CompletableFuture.failedFuture(new IllegalStateException("No managed sky worlds bound"));
        int minCx = area.minX() >> 4, maxCx = area.maxX() >> 4, minCz = area.minZ() >> 4, maxCz = area.maxZ() >> 4;
        boolean withEntities = sky.config.entitySnapshots();
        EntityMode mode = withEntities ? EntityMode.PERSISTENT : EntityMode.NONE;
        Predicate<EntityType> filter = withEntities ? SnapshotEntity::eligibleType : null;
        List<Column> columns = new ArrayList<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (World world : worlds) {
            var dim = Objects.requireNonNull(sky.dimension(world), () -> "Unbound world " + world.getName());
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
        boolean withEntities = sky.config.entitySnapshots();
        return c.world.getChunkAtAsync(cx, cz, false).thenCompose(chunk -> {
            if (chunk == null) throw new SkyProblem("errors.chunk", cx, cz);
            return sky.plugin.scheduler().supplyAtChunk(c.world, cx, cz, () -> {
                boolean ticket = c.world.addPluginChunkTicket(cx, cz, sky.plugin);
                try {
                    if (!c.world.isChunkLoaded(cx, cz)) throw new IllegalStateException("Chunk unloaded during snapshot");
                    int y = c.world.getMinHeight();
                    var box = new ChunkRegionScanner.RegionBox(c.x(), y, c.z(), c.x() + 15, c.world.getMaxHeight() - 1, c.z() + 15);
                    var template = ChunkRegionScanner.captureRegion(c.world, box, c.x(), y, c.z());
                    var biomes = ChunkRegionScanner.captureBiomes(c.world, cx, cz);
                    List<SnapshotEntity> entities = withEntities ? SnapshotEntity.capture(chunk) : List.of();
                    return new Saved(template, biomes, entities);
                } finally {
                    if (ticket) c.world.removePluginChunkTicket(cx, cz, sky.plugin);
                }
            });
        }).thenCompose(saved -> disk.run(() -> save(c.file, saved)));
    }

    private static void save(Path file, Saved saved) {
        var bytes = new CrcBuffer();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            byte[] blocks = saved.blocks.toLz4Bytes();
            out.writeInt(blocks.length);
            out.write(blocks);
            int i = 0;
            var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
            while (i < saved.biomes.length) {
                int start = i;
                Biome biome = saved.biomes[i++];
                while (i < saved.biomes.length && saved.biomes[i] == biome) i++;
                out.writeInt(i - start);
                out.writeUTF(registry.getKeyOrThrow(biome).toString());
            }
            out.writeInt(saved.entities.size());
            for (var entity : saved.entities) entity.write(out);
            appendCrcAndWrite(file, bytes, out);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void appendCrcAndWrite(Path file, CrcBuffer bytes, DataOutputStream out) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(bytes.raw(), 0, bytes.length());
        out.writeLong(crc.getValue());
        AtomicFiles.writeAtomic(file, bytes.toByteArray());
    }

    private static Saved read(Column c) {
        try (var in = new DataInputStream(checkedStream(c.file))) {
            if (in.readInt() != MAGIC) throw new IOException("Invalid snapshot magic");
            int size = in.readInt();
            if (size < 0 || size > in.available()) throw new IOException("Invalid snapshot size");
            var blocks = ChunkTemplate.fromLz4Bytes(in.readNBytes(size));
            int height = c.world.getMaxHeight() - c.world.getMinHeight();
            validateBounds(blocks, height);
            Biome[] biomes = new Biome[height * 4];
            var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
            int index = 0;
            while (index < biomes.length) {
                int length = in.readInt();
                if (length < 1 || length > biomes.length - index) throw new IOException("Invalid biome run");
                var key = NamespacedKey.fromString(in.readUTF());
                Biome biome = key == null ? null : registry.get(key);
                if (biome == null) throw new IOException("Missing biome " + key);
                Arrays.fill(biomes, index, index + length, biome);
                index += length;
            }
            var entities = SnapshotEntity.read(in, c.world.key().toString(), c.x(), c.z());
            if (in.available() != 0) throw new IOException("Trailing snapshot data");
            return new Saved(blocks, biomes, entities);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void validateBounds(ChunkTemplate blocks, int height) throws IOException {
        if (blocks.sizeX() != 16 || blocks.sizeZ() != 16 || blocks.sizeY() != height
                || blocks.originX() != 0 || blocks.originY() != 0 || blocks.originZ() != 0) {
            throw new IOException("Column bounds changed");
        }
    }

    private static ByteArrayInputStream checkedStream(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length < 12) throw new IOException("Truncated snapshot");
        var crc = new CRC32();
        crc.update(bytes, 0, bytes.length - 8);
        if (crc.getValue() != ByteBuffer.wrap(bytes).getLong(bytes.length - 8)) {
            throw new IOException("Snapshot CRC mismatch");
        }
        return new ByteArrayInputStream(bytes, 0, bytes.length - 8);
    }

    private static void manifest(Plan plan, Path folder) {
        var bytes = new CrcBuffer();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            out.writeUTF(plan.blueprint);
            out.writeUTF(plan.dimensions);
            out.writeUTF(plan.primary);
            out.writeInt(plan.homes.length);
            out.write(plan.homes);
            for (var column : plan.columns) {
                out.writeUTF(column.world.getName());
                out.writeLong(column.key);
            }
            appendCrcAndWrite(folder.resolve("manifest.bin"), bytes, out);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    CompletableFuture<Plan> prepare(Island island, @Nullable String name) {
        if (name == null || name.isBlank()) return CompletableFuture.failedFuture(new SkyProblem("errors.missing-snapshot"));
        return disk.supply(() -> {
            if (!listed(island.id()).contains(name)) throw new SkyProblem("errors.missing-snapshot");
            Path folder = root.resolve(island.id().toString()).resolve(name);
            try (var in = new DataInputStream(checkedStream(folder.resolve("manifest.bin")))) {
                return readManifest(in, island, name, folder);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    private Plan readManifest(DataInputStream in, Island island, String name, Path folder) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("Invalid manifest magic");
        String blueprint = in.readUTF(), dimensions = in.readUTF(), primary = in.readUTF();
        int size = in.readInt();
        if (size < 0 || size > in.available()) throw new IOException("Invalid home index");
        byte[] homes = in.readNBytes(size);
        var locations = new HashMap<String, IslandSpot>();
        IslandBinary.homes(homes, locations);
        if (!locations.containsKey(primary)) throw new IOException("Missing primary home");
        for (IslandSpot spot : locations.values()) {
            if (!island.area().contains(NumberConversions.floor(spot.x()), NumberConversions.floor(spot.z()))) {
                throw new SkyProblem("errors.snapshot-bounds");
            }
        }
        return new Plan(name, readManifestColumns(in, island, folder), homes, blueprint, dimensions, primary);
    }

    private List<Column> readManifestColumns(DataInputStream in, Island island, Path folder) throws IOException {
        List<Column> columns = new ArrayList<>();
        while (in.available() > 0) {
            Column c = new Column(sky.world(in.readUTF()), in.readLong(), folder.resolve(columns.size() + ".bin"));
            if (!island.area().contains(c.x(), c.z())) throw new SkyProblem("errors.snapshot-bounds");
            if (!Files.isRegularFile(c.file) || Files.size(c.file) < 12) throw new IOException("Missing or truncated snapshot column");
            columns.add(c);
        }
        return columns;
    }

    CompletableFuture<Void> restore(IslandData data, Plan plan) {
        data.homes.clear();
        IslandBinary.homes(plan.homes, data.homes);
        data.blueprint = plan.blueprint;
        data.meta.put("dimensions", plan.dimensions);
        data.meta.put("primary", plan.primary);
        Map<World, List<Column>> byWorld = new LinkedHashMap<>();
        for (Column c : plan.columns) byWorld.computeIfAbsent(c.world, ignored -> new ArrayList<>()).add(c);
        Map<Column, List<SnapshotEntity>> entities = new LinkedHashMap<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var entry : byWorld.entrySet()) {
            World world = entry.getKey();
            List<Column> cols = entry.getValue();
            chain = chain.thenCompose(v -> restoreWorldBatch(world, cols, entities));
        }
        return chain.thenCompose(v -> restoreEntities(entities));
    }

    private CompletableFuture<Void> restoreWorldBatch(
            World world, List<Column> cols, Map<Column, List<SnapshotEntity>> entities
    ) {
        return disk.supply(() -> {
            List<Map.Entry<Column, Saved>> loaded = new ArrayList<>(cols.size());
            for (Column c : cols) loaded.add(Map.entry(c, read(c)));
            return loaded;
        }).thenCompose(loaded -> {
            BlockEditBatch.Builder merged = BlockEditBatch.builder();
            Map<String, org.bukkit.block.data.BlockData> sharedCache = new HashMap<>();
            List<WorldEditEngine.ColumnBiome> columnBiomes = new ArrayList<>(loaded.size());
            int minY = world.getMinHeight();
            for (var item : loaded) {
                Column c = item.getKey();
                Saved saved = item.getValue();
                if (!saved.entities.isEmpty()) entities.put(c, saved.entities);
                saved.blocks.appendToBatch(merged, c.x(), minY, c.z(), true, sharedCache);
                columnBiomes.add(new WorldEditEngine.ColumnBiome(c.key(), saved.biomes));
            }
            BlockEditBatch batch = merged.build();
            if (batch.isEmpty() && columnBiomes.isEmpty()) return CompletableFuture.completedFuture(null);
            return edits.applyBatchWithBiomes(world, batch, columnBiomes, WorldEditEngine.PasteOptions.ISLAND_PASTE)
                    .thenAccept(res -> {
                        if (res.chunksTouched() < batch.chunkCount()) throw new SkyProblem("errors.paste");
                    });
        });
    }

    private CompletableFuture<Void> restoreEntities(Map<Column, List<SnapshotEntity>> entities) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var entry : entities.entrySet()) {
            Column c = entry.getKey();
            int cx = c.x() >> 4, cz = c.z() >> 4;
            chain = chain.thenCompose(v -> c.world.getChunkAtAsync(cx, cz, false))
                    .thenCompose(chunk -> sky.plugin.scheduler().supplyAtChunk(c.world, cx, cz, () -> {
                        boolean ticket = c.world.addPluginChunkTicket(cx, cz, sky.plugin);
                        try {
                            if (chunk == null || !chunk.isLoaded()) throw new SkyProblem("errors.chunk", cx, cz);
                            for (var entity : entry.getValue()) entity.spawn(c.world, restoring);
                            return (Void) null;
                        } finally {
                            if (ticket) c.world.removePluginChunkTicket(cx, cz, sky.plugin);
                        }
                    }));
        }
        return chain;
    }

    CompletableFuture<Void> prune(UUID id, @Nullable String pinned) {
        return disk.run(() -> {
            Path parent = root.resolve(id.toString());
            int keep = sky.config.snapshotCount();
            int kept = 0;
            for (String name : listed(id)) {
                if (++kept <= keep || name.equals(pinned)) continue;
                deleteFolder(parent.resolve(name));
            }
        }).exceptionally(sky::log);
    }

    CompletableFuture<Void> deleteAll(UUID id) {
        return disk.run(() -> deleteFolder(root.resolve(id.toString()))).exceptionally(sky::log);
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

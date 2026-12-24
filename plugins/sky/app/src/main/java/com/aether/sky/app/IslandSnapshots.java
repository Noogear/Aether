package com.aether.sky.app;

import com.aether.sky.app.storage.IslandBinary;
import com.aether.sky.app.storage.SnapshotEntity;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import org.bukkit.NamespacedKey;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.structure.StructureRotation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.zip.CRC32;

final class IslandSnapshots {
    record Column(World world, long key, Path file) {
        int x() { return PackedPos.chunkX(key) << 4; }
        int z() { return PackedPos.chunkZ(key) << 4; }
    }
    record Saved(ChunkTemplate blocks, Biome[] biomes, List<SnapshotEntity> entities) {}
    record Plan(String name, List<Column> columns, byte[] homes, String blueprint, String dimensions, String primary) {}

    private final SkyRuntime sky;
    private final Path root;
    private final BackgroundIoExecutor disk;
    private final WorldEditEngine edits;
    private final java.util.Set<UUID> restoring = java.util.concurrent.ConcurrentHashMap.newKeySet();

    boolean restoring(org.bukkit.entity.Entity entity) { return restoring.contains(entity.getUniqueId()); }

    IslandSnapshots(SkyRuntime sky) {
        this.sky = sky;
        root = sky.plugin.getDataPath().resolve("snapshots");
        disk = sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        edits = sky.plugin.get(WorldEditEngine.class);
    }

    CompletableFuture<List<String>> list(UUID id) {
        return disk.supply(() -> listed(id));
    }

    private List<String> listed(UUID id) {
        Path path = root.resolve(id.toString());
        if (!Files.isDirectory(path)) return List.of();
        try (var entries = Files.list(path)) {
            return entries.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> Files.isRegularFile(p.resolve("manifest.bin"))).map(p -> p.getFileName().toString())
                    .filter(n -> n.matches("[0-9]{13}")).sorted(Comparator.reverseOrder()).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    CompletableFuture<String> capture(IslandData data) {
        String name = Long.toString(System.currentTimeMillis());
        Path folder = root.resolve(data.id.toString()).resolve(name);
        return sky.journal.snapshot(data.id).thenCompose(dirty -> {
            List<Column> columns = new ArrayList<>();
            dirty.union().forEach((world, keys) -> keys.forEach((long key) ->
                    columns.add(new Column(sky.world(world), key, folder.resolve(columns.size() + ".bin")))));
            if (columns.isEmpty()) throw new SkyProblem("errors.journal");
            var plan = new Plan(name, columns, IslandBinary.homes(data.homes), data.blueprint,
                    data.meta.getOrDefault("dimensions", ""), data.meta.getOrDefault("primary", "main"));
            CompletableFuture<Void> chain = disk.run(() -> createFolder(folder));
            for (Column column : columns) chain = chain.thenCompose(v -> capture(column));
            return chain.thenCompose(v -> disk.supply(() -> {
                manifest(plan, folder);
                return name;
            }));
        });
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
        return c.world.getChunkAtAsync(cx, cz, false).thenCompose(chunk -> {
            if (chunk == null) throw new SkyProblem("errors.chunk", cx, cz);
            return sky.plugin.scheduler().supplyAtChunk(c.world, cx, cz, () -> {
                if (!c.world.isChunkLoaded(cx, cz)) throw new IllegalStateException("Chunk unloaded during snapshot");
                int y = c.world.getMinHeight();
                var box = new ChunkRegionScanner.RegionBox(c.x(), y, c.z(), c.x() + 15, c.world.getMaxHeight() - 1, c.z() + 15);
                var template = ChunkRegionScanner.captureRegion(c.world, box, c.x(), y, c.z());
                return new Saved(template, ChunkRegionScanner.captureBiomes(c.world, cx, cz), SnapshotEntity.capture(chunk));
            });
        }).thenCompose(saved -> disk.run(() -> {
            save(c.file, saved);
            if (!saved.entities.isEmpty()) read(c);
        }));
    }

    private static void save(Path file, Saved saved) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            byte[] blocks = saved.blocks.toLz4Bytes();
            out.writeInt(blocks.length);
            out.write(blocks);
            int i = 0;
            while (i < saved.biomes.length) {
                int start = i;
                Biome biome = saved.biomes[i++];
                while (i < saved.biomes.length && saved.biomes[i] == biome) i++;
                out.writeInt(i - start);
                out.writeUTF(RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME).getKeyOrThrow(biome).toString());
            }
            out.writeInt(saved.entities.size());
            for (var entity : saved.entities) entity.write(out);
            CRC32 crc = new CRC32();
            crc.update(bytes.toByteArray());
            out.writeLong(crc.getValue());
            AtomicFiles.writeAtomic(file, bytes.toByteArray());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static Saved read(Column c) {
        try (var in = new DataInputStream(new ByteArrayInputStream(checkedBytes(c.file)))) {
            int size = in.readInt();
            if (size < 0 || size > in.available()) throw new IOException("Invalid snapshot size");
            var blocks = ChunkTemplate.fromLz4Bytes(in.readNBytes(size));
            int height = c.world.getMaxHeight() - c.world.getMinHeight();
            validateBounds(blocks, height);
            Biome[] biomes = new Biome[height * 4];
            int index = 0;
            while (index < biomes.length) {
                int length = in.readInt();
                if (length < 1 || length > biomes.length - index) throw new IOException("Invalid biome run");
                var key = NamespacedKey.fromString(in.readUTF());
                Biome biome = key == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME).get(key);
                if (biome == null) throw new IOException("Missing biome " + key);
                java.util.Arrays.fill(biomes, index, index + length, biome);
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
                || blocks.originX() != 0 || blocks.originY() != 0 || blocks.originZ() != 0) throw new IOException("Column bounds changed");
    }

    private static byte[] checkedBytes(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length < 12) throw new IOException("Truncated snapshot");
        var crc = new CRC32();
        crc.update(bytes, 0, bytes.length - 8);
        if (crc.getValue() != java.nio.ByteBuffer.wrap(bytes).getLong(bytes.length - 8)) throw new IOException("Snapshot CRC mismatch");
        return java.util.Arrays.copyOf(bytes, bytes.length - 8);
    }

    private static void manifest(Plan plan, Path folder) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeUTF(plan.blueprint);
            out.writeUTF(plan.dimensions);
            out.writeUTF(plan.primary);
            out.writeInt(plan.homes.length);
            out.write(plan.homes);
            for (var column : plan.columns) {
                out.writeUTF(column.world.getName());
                out.writeLong(column.key);
            }
            var crc = new CRC32();
            crc.update(bytes.toByteArray());
            out.writeLong(crc.getValue());
            AtomicFiles.writeAtomic(folder.resolve("manifest.bin"), bytes.toByteArray());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    CompletableFuture<Plan> prepare(Island island, String name) {
        return disk.supply(() -> {
            if (!listed(island.id()).contains(name)) throw new SkyProblem("errors.missing-snapshot");
            Path folder = root.resolve(island.id().toString()).resolve(name);
            List<Column> columns = new ArrayList<>();
            try (var in = new DataInputStream(new ByteArrayInputStream(checkedBytes(folder.resolve("manifest.bin"))))) {
                String blueprint = in.readUTF(), dimensions = in.readUTF(), primary = in.readUTF();
                int size = in.readInt();
                if (size < 0 || size > in.available()) throw new IOException("Invalid home index");
                byte[] homes = in.readNBytes(size);
                var locations = new java.util.HashMap<String, IslandSpot>();
                IslandBinary.homes(homes, locations);
                if (!locations.containsKey(primary)) throw new IOException("Missing primary home");
                while (in.available() > 0) {
                    Column c = new Column(sky.world(in.readUTF()), in.readLong(), folder.resolve(columns.size() + ".bin"));
                    if (!island.area().contains(c.x(), c.z())) throw new IOException("Snapshot exceeds current island bounds");
                    read(c);
                    columns.add(c);
                }
                if (columns.isEmpty()) throw new IOException("Empty snapshot");
                return new Plan(name, columns, homes, blueprint, dimensions, primary);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    CompletableFuture<Void> restore(IslandData data, Plan plan) {
        data.homes.clear();
        IslandBinary.homes(plan.homes, data.homes);
        data.blueprint = plan.blueprint;
        data.meta.put("dimensions", plan.dimensions);
        data.meta.put("primary", plan.primary);
        var entities = new java.util.LinkedHashMap<Column, List<SnapshotEntity>>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Column c : plan.columns) {
            chain = chain.thenCompose(v -> sky.journal.record(data.id, c.world, new long[]{c.key}, false))
                    .thenCompose(v -> disk.supply(() -> read(c))).thenCompose(saved -> {
                        if (!saved.entities.isEmpty()) entities.put(c, saved.entities);
                        return restoreColumn(c, saved);
                    });
        }
        return chain.thenCompose(v -> restoreEntities(entities));
    }

    private CompletableFuture<Void> restoreColumn(Column c, Saved saved) {
        var batch = saved.blocks.toEditBatch(c.x(), c.world.getMinHeight(), c.z(), StructureRotation.NONE, true);
        return edits.applyBatch(c.world, batch, WorldEditEngine.PasteOptions.ISLAND_PASTE).thenCompose(result -> {
            if (result.chunksTouched() != batch.chunkCount()) throw new SkyProblem("errors.chunk", c.x() >> 4, c.z() >> 4);
            return edits.restoreBiomes(c.world, c.key, saved.biomes);
        }).thenAccept(result -> {
            if (result.chunksTouched() != 1) throw new SkyProblem("errors.chunk", c.x() >> 4, c.z() >> 4);
        });
    }

    private CompletableFuture<Void> restoreEntities(java.util.Map<Column, List<SnapshotEntity>> entities) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var entry : entities.entrySet()) {
            var c = entry.getKey();
            int cx = c.x() >> 4, cz = c.z() >> 4;
            chain = chain.thenCompose(v -> c.world.getChunkAtAsync(cx, cz, false))
                    .thenCompose(chunk -> sky.plugin.scheduler().supplyAtChunk(c.world, cx, cz, () -> {
                        if (chunk == null || !chunk.isLoaded()) throw new SkyProblem("errors.chunk", cx, cz);
                        for (var entity : entry.getValue()) entity.spawn(c.world, restoring);
                        return (Void) null;
                    }));
        }
        return chain;
    }

    CompletableFuture<Void> prune(UUID id) {
        return disk.run(() -> {
            Path parent = root.resolve(id.toString());
            for (String name : listed(id).stream().skip(sky.config.snapshotCount()).toList()) {
                Path folder = parent.resolve(name);
                try (var entries = Files.list(folder)) {
                    for (Path file : entries.toList()) {
                        if (file.getFileName().toString().matches("(manifest|[0-9]+)\\.bin")) Files.deleteIfExists(file);
                    }
                    Files.deleteIfExists(folder);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            }
        }).exceptionally(sky::log);
    }
}

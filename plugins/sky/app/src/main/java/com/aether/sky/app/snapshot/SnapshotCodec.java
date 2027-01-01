package com.aether.sky.app.snapshot;

import com.aether.core.io.AtomicFiles;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.snapshot.SnapshotPlan.Column;
import com.aether.sky.app.storage.IslandSpotCodec;
import com.aether.sky.app.world.WorldDirectory;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Biome;
import org.bukkit.util.NumberConversions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.zip.CRC32;

/** Checksums and encodes the column files and manifest of a snapshot. */
final class SnapshotCodec {
    private static final int MAGIC = 0x534E5031;

    private static final class CrcBuffer extends ByteArrayOutputStream {
        byte[] raw() { return buf; }
        int length() { return count; }
    }

    record Saved(ChunkTemplate blocks, Biome[] biomes, List<SnapshotEntity> entities) {}

    private SnapshotCodec() {}

    static void writeColumn(Path file, Saved saved) {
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

    static Saved readColumn(Column c) {
        try (var in = new DataInputStream(checkedStream(c.file()))) {
            if (in.readInt() != MAGIC) throw new IOException("Invalid snapshot magic");
            int size = in.readInt();
            if (size < 0 || size > in.available()) throw new IOException("Invalid snapshot size");
            var blocks = ChunkTemplate.fromLz4Bytes(in.readNBytes(size));
            int height = c.world().getMaxHeight() - c.world().getMinHeight();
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
            var entities = SnapshotEntity.read(in, c.world().key().toString(), c.x(), c.z());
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

    static void writeManifest(SnapshotPlan plan, Path folder) {
        var bytes = new CrcBuffer();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            out.writeUTF(plan.blueprint);
            out.writeUTF(plan.dimensions);
            out.writeUTF(plan.primary);
            byte[] homes = IslandSpotCodec.encodeHomes(plan.homes);
            out.writeInt(homes.length);
            out.write(homes);
            for (var column : plan.columns) {
                out.writeUTF(column.world().getName());
                out.writeLong(column.key());
            }
            appendCrcAndWrite(folder.resolve("manifest.bin"), bytes, out);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static SnapshotPlan readPlan(Island island, Path folder, WorldDirectory worlds) {
        try (var in = new DataInputStream(checkedStream(folder.resolve("manifest.bin")))) {
            return readManifest(in, island, folder, worlds);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static SnapshotPlan readManifest(DataInputStream in, Island island, Path folder, WorldDirectory worlds) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("Invalid manifest magic");
        String blueprint = in.readUTF(), dimensions = in.readUTF(), primary = in.readUTF();
        int size = in.readInt();
        if (size < 0 || size > in.available()) throw new IOException("Invalid home index");
        byte[] homes = in.readNBytes(size);
        var locations = new HashMap<String, IslandSpot>();
        IslandSpotCodec.decodeHomes(homes, locations);
        if (!locations.containsKey(primary)) throw new IOException("Missing primary home");
        for (IslandSpot spot : locations.values()) {
            if (!island.area().contains(NumberConversions.floor(spot.x()), NumberConversions.floor(spot.z()))) {
                throw new SkyProblem("errors.snapshot-bounds");
            }
        }
        return new SnapshotPlan(readManifestColumns(in, island, folder, worlds), locations, blueprint, dimensions, primary, folder.getFileName().toString());
    }

    private static List<Column> readManifestColumns(DataInputStream in, Island island, Path folder, WorldDirectory worlds) throws IOException {
        List<Column> columns = new ArrayList<>();
        while (in.available() > 0) {
            Column c = new Column(worlds.byName(in.readUTF()), in.readLong(), folder.resolve(columns.size() + ".bin"));
            if (!island.area().contains(c.x(), c.z())) throw new SkyProblem("errors.snapshot-bounds");
            if (!Files.isRegularFile(c.file()) || Files.size(c.file()) < 12) throw new IOException("Missing or truncated snapshot column");
            columns.add(c);
        }
        return columns;
    }
}

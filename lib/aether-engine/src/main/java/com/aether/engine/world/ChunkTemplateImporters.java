package com.aether.engine.world;

import com.aether.core.exec.BackgroundIoExecutor;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;

/** Converts compressed Sponge v2/v3 and Mojang structure NBT into cached block templates. */
public final class ChunkTemplateImporters {
    private final BackgroundIoExecutor disk;

    public ChunkTemplateImporters(BackgroundIoExecutor io) {
        disk = io.lane(BackgroundIoExecutor.IoDomain.DISK);
    }

    /** Encodes a chest for templates with vanilla item keys in slot order. */
    public static byte[] chest(java.util.List<String> items) {
        if (items.size() > 27) throw new IllegalArgumentException("Chest overflow");
        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        ListTag stacks = new ListTag();
        for (int slot = 0; slot < items.size(); slot++) {
            CompoundTag stack = new CompoundTag();
            stack.putByte("Slot", (byte) slot);
            stack.putString("id", items.get(slot));
            stack.putInt("count", 1);
            stacks.add(stack);
        }
        chest.put("Items", stacks);
        try {
            return encode(chest);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public CompletableFuture<ChunkTemplate> load(Path path) {
        return disk.supply(() -> {
            try {
                return read(path);
            } catch (IOException ex) {
                throw new UncheckedIOException(path.toString(), ex);
            }
        });
    }

    static ChunkTemplate read(Path path) throws IOException {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".aeth")) return ChunkTemplate.loadFromFile(path);
        if (!name.endsWith(".schem") && !name.endsWith(".nbt")) throw new IOException("Unsupported structure: " + path);
        Path cache = path.resolveSibling(path.getFileName() + ".aeth");
        if (Files.isRegularFile(cache) && Files.getLastModifiedTime(cache).compareTo(Files.getLastModifiedTime(path)) >= 0) {
            return ChunkTemplate.loadFromFile(cache);
        }
        CompoundTag root = NbtIo.readCompressed(path, NbtAccounter.create(128L << 20));
        ChunkTemplate result = name.endsWith(".schem") ? sponge(root.getCompound("Schematic").orElse(root)) : mojang(root);
        result.saveToFile(cache);
        return result;
    }

    private static ChunkTemplate sponge(CompoundTag root) throws IOException {
        int version = root.getIntOr("Version", -1);
        if (version != 2 && version != 3) throw new IOException("Unsupported Sponge version " + version);
        int x = dimension(root, "Width"), y = dimension(root, "Height"), z = dimension(root, "Length");
        int[] offset = root.getIntArray("Offset").orElseGet(() -> new int[3]);
        if (offset.length != 3) throw new IOException("Invalid offset");
        var builder = builder(x, y, z, -offset[0], -offset[1], -offset[2]);
        CompoundTag blocks = version == 3 ? root.getCompound("Blocks").orElseThrow(IOException::new) : root;
        String[] states = palette(blocks.getCompound("Palette").orElseThrow(IOException::new));
        byte[] data = blocks.getByteArray(version == 3 ? "Data" : "BlockData").orElseThrow(IOException::new);
        decode(builder, data, states, x, y, z);
        for (Tag tag : blocks.getListOrEmpty("BlockEntities")) addSpongeEntity(builder, compound(tag));
        return builder.build();
    }

    private static String[] palette(CompoundTag palette) throws IOException {
        String[] states = new String[palette.size()];
        for (String state : palette.keySet()) {
            int id = palette.getIntOr(state, -1);
            if (id < 0 || id >= states.length || states[id] != null) throw new IOException("Invalid palette id");
            states[id] = state;
        }
        return states;
    }

    private static void decode(ChunkTemplate.Builder builder, byte[] data, String[] states, int x, int y, int z) throws IOException {
        int cursor = 0;
        for (int i = 0; i < x * y * z; i++) {
            int start = cursor;
            int id = 0;
            while (true) {
                if (cursor == data.length || cursor - start >= 5) throw new IOException("Invalid block VarInt");
                int value = data[cursor] & 255;
                if (cursor - start == 4 && value > 7) throw new IOException("Block VarInt overflow");
                id |= (value & 127) << ((cursor - start) * 7);
                cursor++;
                if (value < 128) break;
            }
            if (id >= states.length) throw new IOException("Unknown block id");
            builder.set(i % x, i / (x * z), (i / x) % z, states[id]);
        }
        if (cursor != data.length) throw new IOException("Trailing blocks");
    }

    private static int dimension(CompoundTag root, String key) throws IOException {
        return Short.toUnsignedInt(root.getShort(key).orElseThrow(IOException::new));
    }

    private static void addSpongeEntity(ChunkTemplate.Builder builder, CompoundTag entry) throws IOException {
        int[] pos = entry.getIntArray("Pos").orElseThrow(IOException::new);
        if (pos.length != 3) throw new IOException("Invalid entity position");
        CompoundTag data = entry.getCompound("Data").orElse(entry).copy();
        data.remove("Pos");
        data.remove("Id");
        data.putString("id", entry.getString("Id").orElseThrow(IOException::new));
        builder.setBlockEntityNbt(pos[0], pos[1], pos[2], encode(data));
    }

    private static ChunkTemplate mojang(CompoundTag root) throws IOException {
        ListTag size = root.getListOrEmpty("size");
        var builder = builder(coord(size, 0), coord(size, 1), coord(size, 2), 0, 0, 0);
        ListTag palette = root.getList("palette").orElseGet(() -> root.getListOrEmpty("palettes").getListOrEmpty(0));
        String[] states = new String[palette.size()];
        for (int i = 0; i < states.length; i++) {
            CompoundTag state = compound(palette.get(i));
            StringJoiner props = new StringJoiner(",", "[", "]").setEmptyValue("");
            CompoundTag properties = state.getCompoundOrEmpty("Properties");
            for (String prop : properties.keySet()) props.add(prop + "=" + properties.getString(prop).orElseThrow(IOException::new));
            states[i] = state.getString("Name").orElseThrow(IOException::new) + props;
        }
        for (Tag tag : root.getList("blocks").orElseThrow(IOException::new)) {
            CompoundTag entry = compound(tag);
            ListTag pos = entry.getListOrEmpty("pos");
            int x = coord(pos, 0), y = coord(pos, 1), z = coord(pos, 2);
            int id = entry.getIntOr("state", -1);
            if (id < 0 || id >= states.length) throw new IOException("Invalid state id");
            builder.set(x, y, z, states[id]);
            var nbt = entry.getCompound("nbt");
            if (nbt.isPresent()) builder.setBlockEntityNbt(x, y, z, encode(nbt.get()));
        }
        return builder.build();
    }

    private static int coord(ListTag list, int index) throws IOException {
        if (list.size() != 3) throw new IOException("Expected vector of length 3");
        return list.getInt(index).orElseThrow(IOException::new);
    }

    private static CompoundTag compound(Tag tag) throws IOException {
        if (tag instanceof CompoundTag data) return data;
        throw new IOException("Expected compound");
    }

    private static ChunkTemplate.Builder builder(int x, int y, int z, int ox, int oy, int oz) throws IOException {
        if (x <= 0 || y <= 0 || z <= 0 || (long) x * y > (1 << 24) / z) throw new IOException("Invalid structure size");
        return ChunkTemplate.builder(x, y, z, ox, oy, oz);
    }

    private static byte[] encode(CompoundTag tag) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(out));
        return out.toByteArray();
    }
}

package com.aether.engine.world;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;

/** Converts Sponge v2/v3 and Mojang structure NBT into cached block templates. */
public final class ChunkTemplateImporters {
    /** Vanilla container item entry specifying slot, namespaced item ID, and stack count. */
    public record SlotItem(int slot, String itemId, int count) {
        public SlotItem {
            if (slot < 0 || slot >= 27 || count < 1 || count > 64 || itemId == null || itemId.isBlank()) {
                throw new IllegalArgumentException("Invalid container slot item");
            }
        }
    }

    private static final int MAX_PALETTE_ID = 65_536;
    private final BackgroundIoExecutor disk;

    public ChunkTemplateImporters(BackgroundIoExecutor io) {
        disk = io.lane(BackgroundIoExecutor.IoDomain.DISK);
    }

    /** Encodes a chest BlockEntity payload with vanilla item entries. */
    public static byte[] chest(List<SlotItem> items) {
        if (items.size() > 27) throw new IllegalArgumentException("Chest overflow");
        BitSet seen = new BitSet(27);
        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        ListTag stacks = new ListTag();
        for (SlotItem item : items) {
            if (seen.get(item.slot())) throw new IllegalArgumentException("Duplicate chest slot: " + item.slot());
            seen.set(item.slot());
            CompoundTag stack = new CompoundTag();
            stack.putByte("Slot", (byte) item.slot());
            stack.putString("id", item.itemId());
            stack.putInt("count", item.count());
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

    /** Writes a gzip-compressed Sponge v3 schematic on the disk executor. */
    public CompletableFuture<Void> exportSponge(Path path, ChunkTemplate template) {
        return disk.run(() -> {
            try {
                int version = SharedConstants.getCurrentVersion().dataVersion().version();
                AtomicFiles.writeAtomic(path, SpongeTemplate.encode(template, version));
            } catch (IOException ex) {
                throw new UncheckedIOException(path.toString(), ex);
            }
        });
    }

    static ChunkTemplate read(Path path) throws IOException {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".aeth")) return ChunkTemplate.loadFromFile(path);
        if (!name.endsWith(".schem") && !name.endsWith(".nbt")) throw new IOException("Unsupported structure: " + path);
        try {
            CompoundTag root = readNbtAuto(path);
            return name.endsWith(".schem") ? sponge(root.getCompound("Schematic").orElse(root)) : mojang(root);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException ex) {
            throw new IOException("Invalid structure payload: " + path, ex);
        }
    }

    private static CompoundTag readNbtAuto(Path path) throws IOException {
        try (var in = new BufferedInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            in.mark(2);
            int b1 = in.read();
            int b2 = in.read();
            in.reset();
            boolean gzip = b1 == 0x1F && b2 == 0x8B;
            if (gzip) return NbtIo.readCompressed(in, NbtAccounter.create(128L << 20));
            return NbtIo.read(new DataInputStream(in), NbtAccounter.create(128L << 20));
        }
    }

    private static ChunkTemplate sponge(CompoundTag root) throws IOException {
        int version = root.getIntOr("Version", -1);
        if (version != 2 && version != 3) throw new IOException("Unsupported Sponge version " + version);
        int x = dimension(root, "Width"), y = dimension(root, "Height"), z = dimension(root, "Length");
        int[] origin = resolveSpongeOrigin(root, x, y, z);
        var builder = builder(x, y, z, origin[0], origin[1], origin[2]);
        CompoundTag blocks = version == 3 ? root.getCompound("Blocks").orElseThrow(IOException::new) : root;
        String[] states = palette(blocks.getCompound("Palette").orElseThrow(IOException::new));
        byte[] data = blocks.getByteArray(version == 3 ? "Data" : "BlockData").orElseThrow(IOException::new);
        decode(data, states, x * y * z, (state, i) -> builder.set(i % x, i / (x * z), (i / x) % z, state));
        for (Tag tag : blocks.getListOrEmpty("BlockEntities")) addSpongeEntity(builder, compound(tag));
        return SpongeTemplate.content(builder.build(), root, version);
    }

    private static int[] resolveSpongeOrigin(CompoundTag root, int x, int y, int z) throws IOException {
        if (root.contains("Offset")) {
            int[] offset = root.getIntArray("Offset").orElseThrow(IOException::new).clone();
            if (offset.length != 3) throw new IOException("Invalid Sponge Offset");
            for (int i = 0; i < 3; i++) {
                if (Math.abs((long) offset[i]) > 30_000_000) throw new IOException("Offset outside world bounds");
                offset[i] = -offset[i];
            }
            return offset;
        }
        return metadataOrigin(root.getCompoundOrEmpty("Metadata"), x, y, z);
    }

    private static int[] metadataOrigin(CompoundTag m, int x, int y, int z) {
        if (m.contains("WEOffsetX") && m.contains("WEOffsetY") && m.contains("WEOffsetZ")) {
            int ox = -m.getIntOr("WEOffsetX", 0);
            int oy = -m.getIntOr("WEOffsetY", 0);
            int oz = -m.getIntOr("WEOffsetZ", 0);
            if (ox >= 0 && ox < x && oy >= 0 && oy < y && oz >= 0 && oz < z) {
                return new int[]{ox, oy, oz};
            }
        }
        return new int[]{x / 2, 0, z / 2};
    }

    static String[] palette(CompoundTag palette) throws IOException {
        int maxId = -1;
        for (String state : palette.keySet()) {
            int id = palette.getIntOr(state, -1);
            if (id < 0 || id >= MAX_PALETTE_ID) throw new IOException("Invalid palette id: " + id);
            if (id > maxId) maxId = id;
        }
        if (maxId < 0) throw new IOException("Empty palette");
        String[] states = new String[maxId + 1];
        for (String state : palette.keySet()) {
            int id = palette.getIntOr(state, -1);
            if (states[id] != null) throw new IOException("Duplicate palette id: " + id);
            states[id] = state;
        }
        return states;
    }

    static void decode(byte[] data, String[] states, int count, java.util.function.ObjIntConsumer<String> output) throws IOException {
        int cursor = 0;
        for (int i = 0; i < count; i++) {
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
            if (id >= states.length || states[id] == null) throw new IOException("Unknown block id: " + id);
            output.accept(states[id], i);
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
        return SpongeTemplate.withMojangEntities(builder.build(), root);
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

    static byte[] encode(CompoundTag tag) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(out));
        return out.toByteArray();
    }
}

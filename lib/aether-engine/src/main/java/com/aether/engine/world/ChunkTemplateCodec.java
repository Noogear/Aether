package com.aether.engine.world;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4Exception;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Package-private native Paper 26.3 {@code LZ4} binary serializer for {@link ChunkTemplate}
 * storing palette-indexed block states and optional BlockEntity NBT payloads.
 */
final class ChunkTemplateCodec {

    private static final int MAGIC = 0x41455448; // "AETH"
    private static final short FORMAT_VERSION = 2;
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;
    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    private ChunkTemplateCodec() {}

    static ChunkTemplate read(Path path) throws IOException {
        int max = 14 + LZ4.fastCompressor().maxCompressedLength(MAX_PAYLOAD_BYTES);
        try (var input = Files.newByteChannel(path, LinkOption.NOFOLLOW_LINKS)) {
            long size = input.size();
            if (size < 14 || size > max) throw new IOException("Invalid compressed template size");
            ByteBuffer bytes = ByteBuffer.allocate((int) size);
            while (bytes.hasRemaining()) {
                if (input.read(bytes) < 0) throw new IOException("Template truncated during read");
            }
            return decodeLz4(bytes.array());
        }
    }

    static byte[] encodeLz4(ChunkTemplate template) throws IOException {
        byte[] raw = encodePayload(template);
        if (raw.length > MAX_PAYLOAD_BYTES) throw new IOException("Template exceeds 64 MiB");
        LZ4Compressor compressor = LZ4.fastCompressor();
        int maxCompressed = compressor.maxCompressedLength(raw.length);
        byte[] compressed = new byte[maxCompressed];
        int compressedLen = compressor.compress(raw, 0, raw.length, compressed, 0, maxCompressed);

        ByteArrayOutputStream out = new ByteArrayOutputStream(14 + compressedLen);
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.writeInt(MAGIC);
            dos.writeShort(FORMAT_VERSION);
            dos.writeInt(raw.length);
            dos.writeInt(compressedLen);
            dos.write(compressed, 0, compressedLen);
        }
        return out.toByteArray();
    }

    static ChunkTemplate decodeLz4(byte[] encoded) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(encoded))) {
            int magic = dis.readInt();
            if (magic != MAGIC) throw new IOException("Invalid ChunkTemplate magic: 0x" + Integer.toHexString(magic));
            short version = dis.readShort();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported ChunkTemplate version: " + version);
            }
            int rawLen = dis.readInt();
            int compressedLen = dis.readInt();
            if (rawLen <= 0 || compressedLen <= 0 || rawLen > MAX_PAYLOAD_BYTES || compressedLen != dis.available()) {
                throw new IOException("Invalid ChunkTemplate payload sizes: raw=" + rawLen + ", comp=" + compressedLen);
            }
            byte[] raw = new byte[rawLen];
            try {
                int n = LZ4.safeDecompressor().decompress(encoded, 14, compressedLen, raw, 0, rawLen);
                if (n != rawLen) throw new IOException("Incorrect decompressed template size");
                return decodePayload(raw);
            } catch (LZ4Exception | IllegalArgumentException | ArithmeticException ex) {
                throw new IOException("Invalid ChunkTemplate payload", ex);
            }
        }
    }

    private static byte[] encodePayload(ChunkTemplate t) throws IOException {
        int[] indices = t.rawIndices();
        String[] palette = t.rawPalette();
        Int2ObjectOpenHashMap<byte[]> blockEntities = t.rawBlockEntities();
        ByteArrayOutputStream raw = new ByteArrayOutputStream(64 + indices.length * 2);
        try (DataOutputStream dos = new DataOutputStream(raw)) {
            dos.writeInt(t.sizeX());
            dos.writeInt(t.sizeY());
            dos.writeInt(t.sizeZ());
            dos.writeInt(t.originX());
            dos.writeInt(t.originY());
            dos.writeInt(t.originZ());
            dos.writeInt(palette.length);
            for (String entry : palette) dos.writeUTF(entry);
            boolean useShort = palette.length <= 32_767;
            dos.writeBoolean(useShort);
            for (int v : indices) {
                if (useShort) dos.writeShort(v);
                else dos.writeInt(v);
            }
            writeBlockEntities(dos, blockEntities);
            var layers = t.content();
            if (!layers.saveAir() || layers.hasBiomes() || !layers.entities().isEmpty()) {
                NbtIo.write(SpongeTemplate.layers(t), dos);
            }
        }
        return raw.toByteArray();
    }

    private static void writeBlockEntities(DataOutputStream dos, @Nullable Int2ObjectOpenHashMap<byte[]> beMap) throws IOException {
        if (beMap == null || beMap.isEmpty()) {
            dos.writeInt(0);
            return;
        }
        dos.writeInt(beMap.size());
        for (var it = beMap.int2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            byte[] nbt = entry.getValue();
            if (nbt.length > 1024 * 1024) throw new IOException("Oversized BlockEntity");
            dos.writeInt(entry.getIntKey());
            dos.writeInt(nbt.length);
            dos.write(nbt);
        }
    }

    private static ChunkTemplate decodePayload(byte[] raw) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(raw))) {
            int sx = dis.readInt(), sy = dis.readInt(), sz = dis.readInt();
            int ox = dis.readInt(), oy = dis.readInt(), oz = dis.readInt();
            int paletteLen = dis.readInt();
            if (paletteLen < 1 || paletteLen > Math.min(1 << 20, dis.available() / 2)) throw new IOException("Invalid palette size");
            String[] palette = new String[paletteLen];
            for (int i = 0; i < paletteLen; i++) palette[i] = dis.readUTF();
            boolean useShort = dis.readBoolean();
            ChunkTemplate.Bounds bounds = new ChunkTemplate.Bounds(sx, sy, sz, ox, oy, oz);
            int volume = bounds.volume();
            if (volume > Math.min(1 << 24, dis.available() / (useShort ? 2 : 4))) throw new IOException("Invalid volume");
            int[] indices = new int[volume];
            for (int i = 0; i < volume; i++) {
                indices[i] = useShort ? dis.readUnsignedShort() : dis.readInt();
                if (indices[i] < 0 || indices[i] >= paletteLen) throw new IOException("Invalid palette index");
            }
            var template = new ChunkTemplate(bounds, palette, indices, readBlockEntities(dis, volume), TemplateContent.EMPTY);
            if (dis.available() == 0) return template;
            var layers = NbtIo.read(dis, NbtAccounter.create(128L << 20));
            if (dis.available() != 0) throw new IOException("Trailing template data");
            return SpongeTemplate.content(template, layers, 3, SpongeCoordinates.LOCAL);
        }
    }

    private static @Nullable Int2ObjectOpenHashMap<byte[]> readBlockEntities(DataInputStream dis, int volume) throws IOException {
        int count = dis.readInt();
        if (count == 0) return null;
        if (count < 0 || count > Math.min(dis.available() / 8, volume)) throw new IOException("Invalid BlockEntity count");
        Int2ObjectOpenHashMap<byte[]> map = new Int2ObjectOpenHashMap<>(count);
        for (int i = 0; i < count; i++) {
            int flatIdx = dis.readInt();
            if (flatIdx < 0 || flatIdx >= volume || map.containsKey(flatIdx)) throw new IOException("Invalid BlockEntity index");
            int len = dis.readInt();
            if (len < 0 || len > 1024 * 1024) throw new IOException("Invalid BlockEntity NBT length: " + len);
            byte[] bytes = dis.readNBytes(len);
            if (bytes.length != len) throw new IOException("Truncated BlockEntity NBT entry");
            map.put(flatIdx, bytes);
        }
        return map;
    }
}

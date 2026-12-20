package com.aether.engine.world;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FastDecompressor;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Package-private native Paper 26.3 {@code LZ4} binary serializer for {@link ChunkTemplate}
 * supporting both v1 (block states only) and v2 (block states + optional BlockEntity NBT payloads).
 */
final class ChunkTemplateCodec {

    private static final int MAGIC = 0x41455448; // "AETH"
    private static final short VERSION_V1 = 1;
    private static final short VERSION_V2 = 2;
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;
    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    private ChunkTemplateCodec() {}

    static byte[] encodeLz4(ChunkTemplate template) throws IOException {
        byte[] raw = encodePayload(template);
        LZ4Compressor compressor = LZ4.fastCompressor();
        int maxCompressed = compressor.maxCompressedLength(raw.length);
        byte[] compressed = new byte[maxCompressed];
        int compressedLen = compressor.compress(raw, 0, raw.length, compressed, 0, maxCompressed);

        ByteArrayOutputStream out = new ByteArrayOutputStream(14 + compressedLen);
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.writeInt(MAGIC);
            dos.writeShort(VERSION_V2);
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
            if (version != VERSION_V1 && version != VERSION_V2) {
                throw new IOException("Unsupported ChunkTemplate version: " + version);
            }
            int rawLen = dis.readInt();
            int compressedLen = dis.readInt();
            if (rawLen <= 0 || compressedLen <= 0 || rawLen > MAX_PAYLOAD_BYTES) {
                throw new IOException("Invalid ChunkTemplate payload sizes: raw=" + rawLen + ", comp=" + compressedLen);
            }
            byte[] compressed = dis.readNBytes(compressedLen);
            if (compressed.length != compressedLen) throw new IOException("Truncated LZ4 ChunkTemplate payload");
            byte[] raw = new byte[rawLen];
            LZ4FastDecompressor decompressor = LZ4.fastDecompressor();
            decompressor.decompress(compressed, 0, raw, 0, rawLen);
            return decodePayload(raw, version);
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
            dos.writeInt(entry.getIntKey());
            dos.writeInt(nbt.length);
            dos.write(nbt);
        }
    }

    private static ChunkTemplate decodePayload(byte[] raw, short version) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(raw))) {
            int sx = dis.readInt(), sy = dis.readInt(), sz = dis.readInt();
            int ox = dis.readInt(), oy = dis.readInt(), oz = dis.readInt();
            int paletteLen = dis.readInt();
            String[] palette = new String[paletteLen];
            for (int i = 0; i < paletteLen; i++) palette[i] = dis.readUTF();
            boolean useShort = dis.readBoolean();
            ChunkTemplate.Bounds bounds = new ChunkTemplate.Bounds(sx, sy, sz, ox, oy, oz);
            int volume = bounds.volume();
            int[] indices = new int[volume];
            for (int i = 0; i < volume; i++) {
                indices[i] = useShort ? dis.readUnsignedShort() : dis.readInt();
            }
            Int2ObjectOpenHashMap<byte[]> beMap = version >= VERSION_V2 ? readBlockEntities(dis) : null;
            return new ChunkTemplate(bounds, palette, indices, beMap);
        }
    }

    private static @Nullable Int2ObjectOpenHashMap<byte[]> readBlockEntities(DataInputStream dis) throws IOException {
        int count = dis.readInt();
        if (count <= 0) return null;
        Int2ObjectOpenHashMap<byte[]> map = new Int2ObjectOpenHashMap<>(count);
        for (int i = 0; i < count; i++) {
            int flatIdx = dis.readInt();
            int len = dis.readInt();
            if (len < 0 || len > 1024 * 1024) throw new IOException("Invalid BlockEntity NBT length: " + len);
            byte[] bytes = dis.readNBytes(len);
            if (bytes.length != len) throw new IOException("Truncated BlockEntity NBT entry");
            map.put(flatIdx, bytes);
        }
        return map;
    }
}

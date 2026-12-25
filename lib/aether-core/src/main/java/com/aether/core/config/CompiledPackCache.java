package com.aether.core.config;

import com.aether.core.config.ConfigDirectoryHandle.BinaryCodec;
import com.aether.core.io.AtomicFiles;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Package-private persistent binary snapshot cache for {@link ConfigDirectoryHandle} packs.
 * Protected by magic header, format version, codec {@link BinaryCodec#schemaVersion()},
 * {@link CRC32} checksum, and atomic temp-file replacement.
 */
final class CompiledPackCache {

    private static final int MAGIC = 0x41455448; // "AETH"
    private static final int FORMAT_VERSION = 2;
    private static final int HEADER_BYTES = 24;
    private static final long MTIME_GUARD_MILLIS = 2_000L;
    private static final System.Logger LOG = System.getLogger(CompiledPackCache.class.getName());

    /** Single persisted entry record keyed by normalized relative path. */
    record SnapshotEntry<T>(
            String relativePath,
            String entryId,
            long lastModifiedMillis,
            long size,
            @Nullable T value
    ) {}

    private CompiledPackCache() {}

    static <T> Map<String, SnapshotEntry<T>> load(Path cacheFile, BinaryCodec<T> codec) {
        if (!Files.isRegularFile(cacheFile)) return Map.of();
        byte[] all;
        try {
            all = Files.readAllBytes(cacheFile);
        } catch (IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "Failed reading compiled pack cache " + cacheFile, ex);
            return Map.of();
        }
        if (all.length < HEADER_BYTES) return Map.of();
        try (DataInputStream header = new DataInputStream(new ByteArrayInputStream(all, 0, HEADER_BYTES))) {
            if (header.readInt() != MAGIC || header.readInt() != FORMAT_VERSION || header.readInt() != codec.schemaVersion()) {
                return Map.of();
            }
            int payloadLen = header.readInt();
            long expectedCrc = header.readLong();
            if (payloadLen < 4 || payloadLen != all.length - HEADER_BYTES) return Map.of();
            if (crc32(all, HEADER_BYTES, payloadLen) != expectedCrc) return Map.of();
            return readPayload(all, HEADER_BYTES, payloadLen, codec);
        } catch (IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "Ignoring unreadable compiled pack cache " + cacheFile, ex);
            return Map.of();
        }
    }

    static <T> @Nullable Path stageAtomic(Path cacheFile, BinaryCodec<T> codec, Collection<SnapshotEntry<T>> entries) {
        try {
            return AtomicFiles.stageTemp(cacheFile, encodeSingleBuffer(codec, entries));
        } catch (IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "Failed staging compiled pack cache " + cacheFile, ex);
            return null;
        }
    }

    /** Guards against stale cache hits on filesystems with 1-second mtime granularity. */
    static boolean isFreshFingerprint(
            long cachedMtime, long cachedSize, long diskMtime, long diskSize, long nowMillis
    ) {
        return cachedMtime == diskMtime
                && cachedSize == diskSize
                && (nowMillis - diskMtime) > MTIME_GUARD_MILLIS;
    }

    private static <T> Map<String, SnapshotEntry<T>> readPayload(
            byte[] raw, int offset, int length, BinaryCodec<T> codec
    ) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw, offset, length))) {
            int count = in.readInt();
            if (count < 0) return Map.of();
            Map<String, SnapshotEntry<T>> result = new LinkedHashMap<>(Math.min(count, 16_384));
            for (int i = 0; i < count; i++) {
                String rel = BinaryCodec.readString(in);
                String id = BinaryCodec.readString(in);
                long mtime = in.readLong();
                long size = in.readLong();
                T val = in.readBoolean() ? codec.read(in) : null;
                result.put(rel, new SnapshotEntry<>(rel, id, mtime, size, val));
            }
            return Collections.unmodifiableMap(result);
        }
    }

    private static <T> byte[] encodeSingleBuffer(BinaryCodec<T> codec, Collection<SnapshotEntry<T>> entries) throws IOException {
        PatchableByteArrayOutputStream baos = new PatchableByteArrayOutputStream(HEADER_BYTES + Math.max(256, entries.size() * 64));
        baos.reserveHeader(HEADER_BYTES);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(entries.size());
            for (SnapshotEntry<T> entry : entries) {
                BinaryCodec.writeString(out, entry.relativePath());
                BinaryCodec.writeString(out, entry.entryId());
                out.writeLong(entry.lastModifiedMillis());
                out.writeLong(entry.size());
                if (entry.value() != null) {
                    out.writeBoolean(true);
                    codec.write(out, entry.value());
                } else {
                    out.writeBoolean(false);
                }
            }
        }
        int totalLen = baos.size();
        int payloadLen = totalLen - HEADER_BYTES;
        byte[] raw = baos.rawBuffer();
        long checksum = crc32(raw, HEADER_BYTES, payloadLen);
        putIntBE(raw, 0, MAGIC);
        putIntBE(raw, 4, FORMAT_VERSION);
        putIntBE(raw, 8, codec.schemaVersion());
        putIntBE(raw, 12, payloadLen);
        putLongBE(raw, 16, checksum);
        return raw.length == totalLen ? raw : java.util.Arrays.copyOf(raw, totalLen);
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLongBE(byte[] b, int off, long v) {
        putIntBE(b, off, (int) (v >>> 32));
        putIntBE(b, off + 4, (int) v);
    }

    private static final class PatchableByteArrayOutputStream extends ByteArrayOutputStream {
        PatchableByteArrayOutputStream(int capacity) { super(capacity); }
        void reserveHeader(int bytes) { this.count = bytes; }
        byte[] rawBuffer() { return this.buf; }
    }

    private static long crc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return crc.getValue();
    }
}

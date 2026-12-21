package com.aether.core.config;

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
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Corruption-proof persistent binary snapshot cache for {@link ConfigDirectoryHandle} packs.
 * Protected by magic header, format version, codec {@link PackCodec#schemaVersion()}, hardware-accelerated
 * {@link CRC32} checksum, and atomic temp-file replacement. Any corruption or schema mismatch
 * transparently falls back to a clean cold YAML parse without ever crashing startup.
 */
public final class CompiledPackCache {

    private static final int MAGIC = 0x41455448; // "AETH"
    private static final int FORMAT_VERSION = 1;
    private static final int HEADER_BYTES = 24;

    /** Single persisted entry record keyed by normalized relative path. */
    public record SnapshotEntry<T>(
            String relativePath,
            String entryId,
            long lastModifiedMillis,
            long size,
            @Nullable T value
    ) {}

    private CompiledPackCache() {}

    /**
     * Loads a verified binary snapshot into a map keyed by {@code relativePath}.
     * Returns an empty map if the file is absent, corrupted, truncated, or has a mismatched schema version.
     */
    public static <T> Map<String, SnapshotEntry<T>> load(Path cacheFile, PackCodec<T> codec) {
        Objects.requireNonNull(cacheFile, "cacheFile");
        Objects.requireNonNull(codec, "codec");
        if (!Files.isRegularFile(cacheFile)) return Map.of();
        byte[] all;
        try {
            all = Files.readAllBytes(cacheFile);
        } catch (IOException ex) {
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
        } catch (IOException | RuntimeException ex) {
            return Map.of();
        }
    }

    /** Atomically serializes {@code entries} with CRC32 integrity header to {@code cacheFile}. */
    public static <T> boolean saveAtomic(Path cacheFile, PackCodec<T> codec, Collection<SnapshotEntry<T>> entries) {
        Objects.requireNonNull(cacheFile, "cacheFile");
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(entries, "entries");
        try {
            byte[] payload = encodePayload(codec, entries);
            long checksum = crc32(payload, 0, payload.length);
            byte[] full = encodeFrame(codec.schemaVersion(), payload, checksum);
            AtomicFiles.writeAtomic(cacheFile, full);
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    /** Deletes {@code cacheFile} if present, returning {@code true} on deletion and {@code false} otherwise. */
    public static boolean deleteQuietly(Path cacheFile) {
        return AtomicFiles.deleteQuietly(cacheFile);
    }

    private static <T> Map<String, SnapshotEntry<T>> readPayload(
            byte[] raw, int offset, int length, PackCodec<T> codec
    ) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw, offset, length))) {
            int count = in.readInt();
            if (count < 0) return Map.of();
            Map<String, SnapshotEntry<T>> result = new LinkedHashMap<>(Math.min(count, 16_384));
            for (int i = 0; i < count; i++) {
                String rel = in.readUTF();
                String id = in.readUTF();
                long mtime = in.readLong();
                long size = in.readLong();
                T val = in.readBoolean() ? codec.read(in) : null;
                result.put(rel, new SnapshotEntry<>(rel, id, mtime, size, val));
            }
            return Collections.unmodifiableMap(result);
        }
    }

    private static <T> byte[] encodePayload(PackCodec<T> codec, Collection<SnapshotEntry<T>> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, entries.size() * 64));
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(entries.size());
            for (SnapshotEntry<T> entry : entries) {
                out.writeUTF(entry.relativePath());
                out.writeUTF(entry.entryId());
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
        return baos.toByteArray();
    }

    private static byte[] encodeFrame(int schemaVersion, byte[] payload, long checksum) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(HEADER_BYTES + payload.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(schemaVersion);
            out.writeInt(payload.length);
            out.writeLong(checksum);
            out.write(payload);
        }
        return baos.toByteArray();
    }

    private static long crc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return crc.getValue();
    }
}

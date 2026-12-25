package com.aether.gameplay.managedblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.io.AtomicFiles;
import com.aether.core.spatial.PackedPos;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.CRC32;

/**
 * Append-only binary write-ahead log for temporary blocks using per-frame CRC32 validation
 * and atomic snapshot compaction.
 *
 * <p>Frame layout: {@code [magic:4B][op:1B][worldMost:8B][worldLeast:8B][packedPos:8B][dataLen:2B][utf8][crc32:4B]}.
 */
@ThreadSafe
public final class TempBlockWal implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(TempBlockWal.class);
    private static final int MAGIC = 0x41544257; // "ATBW"
    private static final byte OP_PUT = 1;
    private static final byte OP_REMOVE = 2;
    private static final byte OP_SNAPSHOT = 3;
    private static final int HEADER_BYTES = 31;
    private static final int TRAILER_BYTES = 4;
    private static final int FRAME_OVERHEAD = HEADER_BYTES + TRAILER_BYTES;
    private static final int MAX_DATA_BYTES = 65_535;
    private static final int COMPACT_RECORD_THRESHOLD = 4_096;
    private static final int COMPACT_BLOAT_MIN_RECORDS = 64;

    /** Persisted temporary block state reconstructed from WAL replay or written during compaction. */
    public record SavedBlock(UUID worldId, long packedPos, String blockData) {
        public SavedBlock {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(blockData, "blockData");
        }

        public int x() {
            return PackedPos.blockX(packedPos);
        }

        public int y() {
            return PackedPos.blockY(packedPos);
        }

        public int z() {
            return PackedPos.blockZ(packedPos);
        }
    }

    private final Path file;
    private final Object lock = new Object();
    private final CRC32 crc32 = new CRC32();
    private byte[] scratchBytes = new byte[512];
    private ByteBuffer scratchBuf = ByteBuffer.wrap(scratchBytes);
    private FileChannel channel;
    private int appendedRecords;
    private boolean closed;

    public TempBlockWal(Path file) {
        this.file = Objects.requireNonNull(file, "file");
    }

    public Path file() {
        return file;
    }

    public int appendedRecordCount() {
        synchronized (lock) {
            return appendedRecords;
        }
    }

    /** Returns {@code true} when log growth justifies an atomic snapshot compaction. */
    public boolean needsCompaction(int liveCount) {
        synchronized (lock) {
            return appendedRecords >= COMPACT_RECORD_THRESHOLD
                    || (appendedRecords >= COMPACT_BLOAT_MIN_RECORDS && appendedRecords > Math.max(16, liveCount * 3));
        }
    }

    /** Appends a single {@code PUT} frame for a newly placed temporary block. */
    public void appendPut(UUID worldId, long packedPos, String blockData) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(blockData, "blockData");
        synchronized (lock) {
            if (closed) {
                return;
            }
            try {
                FileChannel ch = ensureOpenLocked();
                int len = encodeFrameLocked(OP_PUT, worldId, packedPos, blockData);
                writeFully(ch, len);
                appendedRecords++;
            } catch (IOException ex) {
                LOGGER.warn("Failed appending PUT frame to temporary block WAL {}", file, ex);
            }
        }
    }

    /** Appends a single {@code REMOVE} frame for a restored temporary block. */
    public void appendRemove(UUID worldId, long packedPos) {
        Objects.requireNonNull(worldId, "worldId");
        synchronized (lock) {
            if (closed) {
                return;
            }
            try {
                FileChannel ch = ensureOpenLocked();
                int len = encodeFrameLocked(OP_REMOVE, worldId, packedPos, null);
                writeFully(ch, len);
                appendedRecords++;
            } catch (IOException ex) {
                LOGGER.warn("Failed appending REMOVE frame to temporary block WAL {}", file, ex);
            }
        }
    }

    /** Atomically replaces the WAL file with snapshot frames for {@code liveEntries} (or deletes if empty). */
    public void compact(Collection<SavedBlock> liveEntries) {
        Objects.requireNonNull(liveEntries, "liveEntries");
        synchronized (lock) {
            closeChannelLocked();
            if (liveEntries.isEmpty()) {
                AtomicFiles.deleteQuietly(file);
                appendedRecords = 0;
                return;
            }
            try {
                byte[] snapshot = encodeSnapshot(liveEntries);
                AtomicFiles.writeAtomic(file, snapshot);
                appendedRecords = liveEntries.size();
            } catch (IOException ex) {
                LOGGER.warn("Failed compacting temporary block WAL {}", file, ex);
            }
        }
    }

    /** Replays valid frames from {@code file}, safely stopping at any truncated or CRC-invalid tail frame. */
    public static List<SavedBlock> replay(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException ex) {
            LOGGER.warn("Failed reading temporary block WAL {}", file, ex);
            return List.of();
        }
        return decodeFrames(file, bytes);
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
            closeChannelLocked();
        }
    }

    private static List<SavedBlock> decodeFrames(Path file, byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        CRC32 crc = new CRC32();
        Map<UUID, Long2ObjectOpenHashMap<String>> active = new HashMap<>();
        int validFrames = 0;
        while (buf.remaining() >= FRAME_OVERHEAD) {
            int frameStart = buf.position();
            int magic = buf.getInt();
            byte op = buf.get();
            if (magic != MAGIC || !isValidOp(op)) {
                LOGGER.warn("Corrupted WAL header at offset {} in {}; recovered {} valid frames", frameStart, file, validFrames);
                break;
            }
            long worldMost = buf.getLong();
            long worldLeast = buf.getLong();
            long packedPos = buf.getLong();
            int dataLen = buf.getShort() & 0xFFFF;
            if (buf.remaining() < dataLen + TRAILER_BYTES) {
                LOGGER.warn("Truncated WAL frame at offset {} in {}; recovered {} valid frames", frameStart, file, validFrames);
                break;
            }
            int payloadLen = HEADER_BYTES + dataLen;
            crc.reset();
            crc.update(bytes, frameStart, payloadLen);
            int expectedCrc = (int) crc.getValue();
            int actualCrc = buf.getInt(frameStart + payloadLen);
            if (expectedCrc != actualCrc) {
                LOGGER.warn("CRC32 mismatch at offset {} in {}; recovered {} valid frames", frameStart, file, validFrames);
                break;
            }
            applyFrame(active, op, new UUID(worldMost, worldLeast), packedPos, bytes, frameStart + HEADER_BYTES, dataLen);
            buf.position(frameStart + payloadLen + TRAILER_BYTES);
            validFrames++;
        }
        return flattenActive(active);
    }

    private static void applyFrame(
            Map<UUID, Long2ObjectOpenHashMap<String>> active,
            byte op,
            UUID worldId,
            long packedPos,
            byte[] bytes,
            int dataOffset,
            int dataLen
    ) {
        if (op == OP_REMOVE) {
            Long2ObjectOpenHashMap<String> worldMap = active.get(worldId);
            if (worldMap != null) {
                worldMap.remove(packedPos);
                if (worldMap.isEmpty()) {
                    active.remove(worldId);
                }
            }
            return;
        }
        String blockData = new String(bytes, dataOffset, dataLen, StandardCharsets.UTF_8);
        active.computeIfAbsent(worldId, ignored -> new Long2ObjectOpenHashMap<>()).put(packedPos, blockData);
    }

    private static List<SavedBlock> flattenActive(Map<UUID, Long2ObjectOpenHashMap<String>> active) {
        if (active.isEmpty()) {
            return List.of();
        }
        int total = 0;
        for (Long2ObjectOpenHashMap<String> map : active.values()) {
            total += map.size();
        }
        List<SavedBlock> result = new ArrayList<>(total);
        for (Map.Entry<UUID, Long2ObjectOpenHashMap<String>> worldEntry : active.entrySet()) {
            UUID worldId = worldEntry.getKey();
            var it = worldEntry.getValue().long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                var entry = it.next();
                result.add(new SavedBlock(worldId, entry.getLongKey(), entry.getValue()));
            }
        }
        return result;
    }

    private static byte[] encodeSnapshot(Collection<SavedBlock> liveEntries) {
        int totalBytes = 0;
        List<byte[]> encodedData = new ArrayList<>(liveEntries.size());
        for (SavedBlock entry : liveEntries) {
            byte[] utf8 = entry.blockData().getBytes(StandardCharsets.UTF_8);
            if (utf8.length > MAX_DATA_BYTES) {
                throw new IllegalArgumentException("BlockData exceeds WAL max frame size: " + utf8.length);
            }
            encodedData.add(utf8);
            totalBytes += FRAME_OVERHEAD + utf8.length;
        }
        byte[] out = new byte[totalBytes];
        ByteBuffer buf = ByteBuffer.wrap(out);
        CRC32 crc = new CRC32();
        int idx = 0;
        for (SavedBlock entry : liveEntries) {
            byte[] utf8 = encodedData.get(idx++);
            writeFrame(buf, crc, OP_SNAPSHOT, entry.worldId(), entry.packedPos(), utf8, utf8.length);
        }
        return out;
    }

    private int encodeFrameLocked(byte op, UUID worldId, long packedPos, @org.jspecify.annotations.Nullable String blockData) {
        if (blockData == null) {
            ensureCapacityLocked(FRAME_OVERHEAD);
            scratchBuf.clear();
            writeHeaderLocked(op, worldId, packedPos, 0);
            return appendCrcLocked(HEADER_BYTES);
        }
        int strLen = blockData.length();
        if (isAscii(blockData, strLen)) {
            if (strLen > MAX_DATA_BYTES) {
                throw new IllegalArgumentException("BlockData exceeds WAL max frame size: " + strLen);
            }
            ensureCapacityLocked(FRAME_OVERHEAD + strLen);
            scratchBuf.clear();
            writeHeaderLocked(op, worldId, packedPos, strLen);
            for (int i = 0; i < strLen; i++) {
                scratchBytes[HEADER_BYTES + i] = (byte) blockData.charAt(i);
            }
            return appendCrcLocked(HEADER_BYTES + strLen);
        }
        byte[] utf8 = blockData.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_DATA_BYTES) {
            throw new IllegalArgumentException("BlockData exceeds WAL max frame size: " + utf8.length);
        }
        ensureCapacityLocked(FRAME_OVERHEAD + utf8.length);
        scratchBuf.clear();
        writeHeaderLocked(op, worldId, packedPos, utf8.length);
        System.arraycopy(utf8, 0, scratchBytes, HEADER_BYTES, utf8.length);
        return appendCrcLocked(HEADER_BYTES + utf8.length);
    }

    private void writeHeaderLocked(byte op, UUID worldId, long packedPos, int dataLen) {
        scratchBuf.putInt(MAGIC);
        scratchBuf.put(op);
        scratchBuf.putLong(worldId.getMostSignificantBits());
        scratchBuf.putLong(worldId.getLeastSignificantBits());
        scratchBuf.putLong(packedPos);
        scratchBuf.putShort((short) dataLen);
    }

    private int appendCrcLocked(int payloadLen) {
        crc32.reset();
        crc32.update(scratchBytes, 0, payloadLen);
        scratchBuf.position(payloadLen);
        scratchBuf.putInt((int) crc32.getValue());
        return payloadLen + TRAILER_BYTES;
    }

    private static void writeFrame(
            ByteBuffer buf, CRC32 crc, byte op, UUID worldId, long packedPos, byte[] data, int dataLen
    ) {
        int start = buf.position();
        buf.putInt(MAGIC);
        buf.put(op);
        buf.putLong(worldId.getMostSignificantBits());
        buf.putLong(worldId.getLeastSignificantBits());
        buf.putLong(packedPos);
        buf.putShort((short) dataLen);
        if (dataLen > 0) {
            buf.put(data, 0, dataLen);
        }
        int payloadLen = HEADER_BYTES + dataLen;
        crc.reset();
        crc.update(buf.array(), start, payloadLen);
        buf.putInt((int) crc.getValue());
    }

    private void ensureCapacityLocked(int required) {
        if (scratchBytes.length >= required) {
            return;
        }
        int nextSize = Math.max(required, scratchBytes.length * 2);
        scratchBytes = new byte[nextSize];
        scratchBuf = ByteBuffer.wrap(scratchBytes);
    }

    private FileChannel ensureOpenLocked() throws IOException {
        if (channel != null && channel.isOpen()) {
            return channel;
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        channel = FileChannel.open(
                file,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
        );
        return channel;
    }

    private void writeFully(FileChannel ch, int frameLen) throws IOException {
        scratchBuf.position(0).limit(frameLen);
        while (scratchBuf.hasRemaining()) {
            ch.write(scratchBuf);
        }
    }

    private void closeChannelLocked() {
        FileChannel ch = this.channel;
        this.channel = null;
        if (ch == null) {
            return;
        }
        try {
            ch.close();
        } catch (IOException ex) {
            LOGGER.warn("Failed closing temporary block WAL {}", file, ex);
        }
    }

    private static boolean isValidOp(byte op) {
        return op == OP_PUT || op == OP_REMOVE || op == OP_SNAPSHOT;
    }

    private static boolean isAscii(String value, int length) {
        for (int i = 0; i < length; i++) {
            if (value.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }
}

package com.aether.gameplay.managedblock;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.spatial.PackedPos;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.zip.CRC32;

/**
 * Package-private crash-safe temporary-block journal with CRC32 checksum verification,
 * single-flight coalesced async flushing, and deferred unloaded-world recovery.
 */
final class TempBlockJournal {

    private static final int MAGIC = 0x4154_424A; // "ATBJ"
    private static final int MIN_FILE_BYTES = 12; // 4B magic + 4B count + 4B CRC32
    private static final System.Logger LOGGER = System.getLogger(TempBlockJournal.class.getName());

    record SavedBlock(UUID worldId, long packedPos, String blockData) {
        SavedBlock {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(blockData, "blockData");
        }

        int x() { return PackedPos.blockX(packedPos); }
        int y() { return PackedPos.blockY(packedPos); }
        int z() { return PackedPos.blockZ(packedPos); }
    }

    private final @Nullable BackgroundIoExecutor io;
    private final @Nullable Path file;
    private final ConcurrentHashMap<UUID, List<SavedBlock>> pendingRecovery = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicBoolean flushDirty = new AtomicBoolean(false);
    private volatile boolean closed;

    TempBlockJournal(@Nullable BackgroundIoExecutor io, @Nullable Path file) {
        this.io = io;
        this.file = file;
    }

    int pendingCount() {
        int total = 0;
        for (List<SavedBlock> list : pendingRecovery.values()) {
            total += list.size();
        }
        return total;
    }

    void deferBlock(SavedBlock entry) {
        pendingRecovery.compute(entry.worldId(), (ignored, list) -> appendPending(list, entry));
    }

    void scheduleFlush(Supplier<List<SavedBlock>> liveSnapshot) {
        if (file == null || closed) {
            return;
        }
        if (io == null) {
            writeSnapshotLocked(liveSnapshot);
            return;
        }
        flushDirty.set(true);
        if (flushScheduled.compareAndSet(false, true)) {
            io.execute(() -> drainFlushes(liveSnapshot));
        }
    }

    int recoverFromDisk(
            BiConsumer<World, SavedBlock> restoreAction,
            Runnable onNeedsListener,
            Supplier<List<SavedBlock>> liveSnapshot
    ) {
        if (file == null) {
            return 0;
        }
        List<SavedBlock> saved = read(file);
        if (saved.isEmpty()) {
            AtomicFiles.deleteQuietly(file);
            return 0;
        }
        int scheduled = 0;
        for (SavedBlock entry : saved) {
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(entry.worldId()) : null;
            if (world != null) {
                restoreAction.accept(world, entry);
                scheduled++;
            } else {
                deferBlock(entry);
            }
        }
        if (!pendingRecovery.isEmpty()) {
            onNeedsListener.run();
        }
        writeSnapshotLocked(liveSnapshot);
        return scheduled;
    }

    int recoverWorld(
            World world,
            BiConsumer<World, SavedBlock> restoreAction,
            Supplier<List<SavedBlock>> liveSnapshot
    ) {
        List<SavedBlock> entries = pendingRecovery.remove(world.getUID());
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        for (int i = 0, n = entries.size(); i < n; i++) {
            restoreAction.accept(world, entries.get(i));
        }
        scheduleFlush(liveSnapshot);
        return entries.size();
    }

    void closeAndFlush() {
        closed = true;
        if (file != null) {
            writeLock.lock();
            try {
                write(file, snapshotPendingOnly());
            } finally {
                writeLock.unlock();
            }
        }
        pendingRecovery.clear();
    }

    static void write(Path target, List<SavedBlock> entries) {
        if (entries.isEmpty()) {
            AtomicFiles.deleteQuietly(target);
            return;
        }
        ByteArrayOutputStream raw = new ByteArrayOutputStream(8 + entries.size() * 48 + 4);
        try (DataOutputStream out = new DataOutputStream(raw)) {
            out.writeInt(MAGIC);
            out.writeInt(entries.size());
            for (int i = 0, n = entries.size(); i < n; i++) {
                SavedBlock b = entries.get(i);
                out.writeLong(b.worldId().getMostSignificantBits());
                out.writeLong(b.worldId().getLeastSignificantBits());
                out.writeLong(b.packedPos());
                out.writeUTF(b.blockData());
            }
            out.flush();
            byte[] payload = raw.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(payload);
            byte[] framed = new byte[payload.length + 4];
            System.arraycopy(payload, 0, framed, 0, payload.length);
            int sum = (int) crc.getValue();
            framed[payload.length] = (byte) (sum >>> 24);
            framed[payload.length + 1] = (byte) (sum >>> 16);
            framed[payload.length + 2] = (byte) (sum >>> 8);
            framed[payload.length + 3] = (byte) sum;
            AtomicFiles.writeAtomicUnchecked(target, framed);
        } catch (IOException ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed serializing temp-block journal " + target, ex);
        }
    }

    static List<SavedBlock> read(Path source) {
        if (!Files.exists(source)) {
            return List.of();
        }
        byte[] framed;
        try {
            framed = Files.readAllBytes(source);
        } catch (IOException ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed reading temp-block journal " + source, ex);
            return List.of();
        }
        if (framed.length < MIN_FILE_BYTES || !verifyChecksum(framed)) {
            LOGGER.log(System.Logger.Level.WARNING, "Discarding corrupt temp-block journal " + source);
            return List.of();
        }
        return decodePayload(source, framed);
    }

    private void drainFlushes(Supplier<List<SavedBlock>> liveSnapshot) {
        try {
            while (flushDirty.getAndSet(false) && !closed) {
                writeSnapshotLocked(liveSnapshot);
            }
        } finally {
            flushScheduled.set(false);
            if (flushDirty.get() && !closed && io != null && flushScheduled.compareAndSet(false, true)) {
                io.execute(() -> drainFlushes(liveSnapshot));
            }
        }
    }

    private void writeSnapshotLocked(Supplier<List<SavedBlock>> liveSnapshot) {
        if (file == null) {
            return;
        }
        writeLock.lock();
        try {
            if (closed) {
                return;
            }
            List<SavedBlock> merged = snapshotPendingOnly();
            merged.addAll(liveSnapshot.get());
            write(file, merged);
        } finally {
            writeLock.unlock();
        }
    }

    private List<SavedBlock> snapshotPendingOnly() {
        List<SavedBlock> out = new ArrayList<>(pendingCount());
        for (List<SavedBlock> deferred : pendingRecovery.values()) {
            out.addAll(deferred);
        }
        return out;
    }

    private static List<SavedBlock> appendPending(@Nullable List<SavedBlock> existing, SavedBlock entry) {
        List<SavedBlock> next = existing == null ? new ArrayList<>(4) : new ArrayList<>(existing.size() + 1);
        if (existing != null) {
            next.addAll(existing);
        }
        next.add(entry);
        return List.copyOf(next);
    }

    private static boolean verifyChecksum(byte[] framed) {
        int payloadLen = framed.length - 4;
        int expected = ((framed[payloadLen] & 0xFF) << 24)
                | ((framed[payloadLen + 1] & 0xFF) << 16)
                | ((framed[payloadLen + 2] & 0xFF) << 8)
                | (framed[payloadLen + 3] & 0xFF);
        CRC32 crc = new CRC32();
        crc.update(framed, 0, payloadLen);
        return (int) crc.getValue() == expected;
    }

    private static List<SavedBlock> decodePayload(Path source, byte[] framed) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(framed, 0, framed.length - 4))) {
            if (in.readInt() != MAGIC) {
                LOGGER.log(System.Logger.Level.WARNING, "Invalid temp-block journal header in " + source);
                return List.of();
            }
            int count = in.readInt();
            if (count < 0 || count > framed.length) {
                return List.of();
            }
            List<SavedBlock> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                long most = in.readLong();
                long least = in.readLong();
                long packedPos = in.readLong();
                String data = in.readUTF();
                out.add(new SavedBlock(new UUID(most, least), packedPos, data));
            }
            return out;
        } catch (IOException ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Truncated temp-block journal " + source, ex);
            return List.of();
        }
    }
}

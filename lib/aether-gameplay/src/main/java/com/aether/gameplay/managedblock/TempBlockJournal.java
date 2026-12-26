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
import java.io.UncheckedIOException;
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

    private record Position(UUID worldId, long packedPos) {}

    record SavedBlock(UUID worldId, long packedPos, String blockData) {
        SavedBlock {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(blockData, "blockData");
        }

        private Position position() { return new Position(worldId, packedPos); }
        int x() { return PackedPos.blockX(packedPos); }
        int y() { return PackedPos.blockY(packedPos); }
        int z() { return PackedPos.blockZ(packedPos); }
    }

    private final @Nullable BackgroundIoExecutor io;
    private final @Nullable Path file;
    private final ConcurrentHashMap<Position, SavedBlock> pendingRecovery = new ConcurrentHashMap<>();
    private final java.util.Set<SavedBlock> dispatched = ConcurrentHashMap.newKeySet();
    private volatile boolean readFailed;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicBoolean flushDirty = new AtomicBoolean(false);
    private volatile boolean closed;

    TempBlockJournal(@Nullable BackgroundIoExecutor io, @Nullable Path file) {
        this.io = io;
        this.file = file;
    }

    int pendingCount() { return pendingRecovery.size(); }

    boolean isPending(UUID worldId, long packedPos) {
        return !pendingRecovery.isEmpty() && pendingRecovery.containsKey(new Position(worldId, packedPos));
    }

    void deferBlock(SavedBlock entry) { pendingRecovery.putIfAbsent(entry.position(), entry); }

    void restored(SavedBlock entry, Supplier<List<SavedBlock>> liveSnapshot) {
        pendingRecovery.remove(entry.position(), entry);
        dispatched.remove(entry);
        scheduleFlush(liveSnapshot);
    }

    void failed(SavedBlock entry) { dispatched.remove(entry); }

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
            Runnable onNeedsListener
    ) {
        if (file == null) {
            return 0;
        }
        readFailed = true;
        List<SavedBlock> saved = read(file);
        saved.forEach(this::deferBlock);
        readFailed = false;
        if (saved.isEmpty()) {
            AtomicFiles.deleteQuietly(file);
            return 0;
        }
        int scheduled = 0;
        for (SavedBlock entry : pendingRecovery.values()) {
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(entry.worldId()) : null;
            if (world != null && dispatch(world, entry, restoreAction)) scheduled++;
        }
        if (!pendingRecovery.isEmpty()) {
            onNeedsListener.run();
        }
        return scheduled;
    }

    int recoverWorld(World world, BiConsumer<World, SavedBlock> restoreAction) {
        int scheduled = 0;
        for (var entry : pendingRecovery.values()) {
            if (world.getUID().equals(entry.worldId()) && dispatch(world, entry, restoreAction)) scheduled++;
        }
        return scheduled;
    }

    private boolean dispatch(World world, SavedBlock entry, BiConsumer<World, SavedBlock> restoreAction) {
        if (!dispatched.add(entry)) return false;
        if (pendingRecovery.get(entry.position()) != entry) {
            dispatched.remove(entry);
            return false;
        }
        try {
            restoreAction.accept(world, entry);
            return true;
        } catch (RuntimeException | Error error) {
            failed(entry);
            throw error;
        }
    }

    void closeAndFlush() {
        closed = true;
        if (file != null && !readFailed) {
            writeLock.lock();
            try {
                write(file, snapshotPendingOnly());
            } finally {
                writeLock.unlock();
            }
        }
        pendingRecovery.clear();
        dispatched.clear();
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
            throw new UncheckedIOException("Failed serializing temp-block journal " + target, ex);
        }
    }

    static List<SavedBlock> read(Path source) {
        if (Files.notExists(source)) {
            return List.of();
        }
        byte[] framed;
        try {
            framed = Files.readAllBytes(source);
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot read journal " + source, ex);
        }
        if (framed.length < MIN_FILE_BYTES || !verifyChecksum(framed)) {
            throw new IllegalStateException("Corrupt temp-block journal " + source);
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
            if (closed || readFailed) {
                return;
            }
            var live = liveSnapshot.get();
            if (pendingRecovery.isEmpty()) {
                write(file, live);
            } else {
                var merged = new java.util.HashMap<>(pendingRecovery);
                for (var entry : live) merged.putIfAbsent(entry.position(), entry);
                write(file, new ArrayList<>(merged.values()));
            }
        } finally {
            writeLock.unlock();
        }
    }

    private List<SavedBlock> snapshotPendingOnly() {
        return new ArrayList<>(pendingRecovery.values());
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
                throw new IOException("Bad journal header");
            }
            int count = in.readInt();
            if (count < 0 || count > (framed.length - MIN_FILE_BYTES) / 26) {
                throw new IOException("Invalid journal entry count");
            }
            List<SavedBlock> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                long most = in.readLong();
                long least = in.readLong();
                long packedPos = in.readLong();
                String data = in.readUTF();
                out.add(new SavedBlock(new UUID(most, least), packedPos, data));
            }
            if (in.read() != -1) throw new IOException("Trailing journal payload");
            return out;
        } catch (IOException ex) {
            throw new UncheckedIOException("Malformed temp-block journal " + source, ex);
        }
    }
}

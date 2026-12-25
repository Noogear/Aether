package com.aether.gameplay.managedblock;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.UUID;

/**
 * Package-private coordinator encapsulating {@link TempBlockWal} asynchronous append scheduling,
 * threshold compaction, and deferred multi-world crash recovery for {@link ManagedBlockService}.
 */
final class TempBlockRecovery {

    private final @Nullable BackgroundIoExecutor io;
    private final @Nullable TempBlockWal wal;
    private final ConcurrentHashMap<UUID, List<TempBlockWal.SavedBlock>> pendingRecovery = new ConcurrentHashMap<>();
    private final AtomicBoolean compactPending = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    TempBlockRecovery(@Nullable BackgroundIoExecutor io, @Nullable Path walFile) {
        this.io = io;
        this.wal = walFile != null ? new TempBlockWal(walFile) : null;
    }

    int pendingCount() {
        int total = 0;
        for (List<TempBlockWal.SavedBlock> list : pendingRecovery.values()) {
            total += list.size();
        }
        return total;
    }

    boolean hasPending() {
        return !pendingRecovery.isEmpty();
    }

    void deferBlock(TempBlockWal.SavedBlock entry) {
        pendingRecovery.compute(entry.worldId(), (ignored, list) -> appendPending(list, entry));
    }

    void appendPut(UUID worldId, long packedPos, String originalData) {
        submit(() -> {
            if (!closed.get() && wal != null) {
                wal.appendPut(worldId, packedPos, originalData);
            }
        });
    }

    void appendRemoveAndMaybeCompact(
            UUID worldId, long packedPos, IntSupplier liveTempCount,
            Supplier<List<TempBlockWal.SavedBlock>> liveSnapshot
    ) {
        submit(() -> {
            if (closed.get() || wal == null) {
                return;
            }
            wal.appendRemove(worldId, packedPos);
            if (wal.needsCompaction(liveTempCount.getAsInt() + pendingCount())
                    && compactPending.compareAndSet(false, true)) {
                try {
                    wal.compact(mergeWithPending(liveSnapshot.get()));
                } finally {
                    compactPending.set(false);
                }
            }
        });
    }

    int recoverFromDisk(
            java.util.function.BiConsumer<World, TempBlockWal.SavedBlock> restoreAction,
            Runnable onNeedsListener,
            IntSupplier liveTempCount,
            Supplier<List<TempBlockWal.SavedBlock>> liveSnapshot
    ) {
        if (wal == null) {
            return 0;
        }
        List<TempBlockWal.SavedBlock> saved = TempBlockWal.replay(wal.file());
        if (saved.isEmpty()) {
            AtomicFiles.deleteQuietly(wal.file());
            return 0;
        }
        int scheduled = 0;
        for (TempBlockWal.SavedBlock entry : saved) {
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(entry.worldId()) : null;
            if (world != null) {
                restoreAction.accept(world, entry);
                scheduled++;
            } else {
                deferBlock(entry);
            }
        }
        if (pendingRecovery.isEmpty() && liveTempCount.getAsInt() == 0) {
            wal.compact(List.of());
        } else {
            onNeedsListener.run();
            wal.compact(mergeWithPending(liveSnapshot.get()));
        }
        return scheduled;
    }

    int recoverWorld(
            World world,
            java.util.function.BiConsumer<World, TempBlockWal.SavedBlock> restoreAction,
            IntSupplier liveTempCount,
            Supplier<List<TempBlockWal.SavedBlock>> liveSnapshot
    ) {
        List<TempBlockWal.SavedBlock> entries = pendingRecovery.remove(world.getUID());
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        for (int i = 0, n = entries.size(); i < n; i++) {
            restoreAction.accept(world, entries.get(i));
        }
        if (wal != null) {
            if (pendingRecovery.isEmpty() && liveTempCount.getAsInt() == 0) {
                submit(() -> wal.compact(List.of()));
            } else {
                submit(() -> wal.compact(mergeWithPending(liveSnapshot.get())));
            }
        }
        return entries.size();
    }

    void closeAndCompact() {
        closed.set(true);
        if (wal != null) {
            wal.compact(snapshotPendingOnly());
            wal.close();
        }
        pendingRecovery.clear();
    }

    private void submit(Runnable task) {
        if (closed.get() || wal == null) {
            return;
        }
        if (io == null) {
            task.run();
        } else {
            io.execute(task);
        }
    }

    private List<TempBlockWal.SavedBlock> mergeWithPending(List<TempBlockWal.SavedBlock> live) {
        List<TempBlockWal.SavedBlock> out = snapshotPendingOnly();
        out.addAll(live);
        return out;
    }

    private List<TempBlockWal.SavedBlock> snapshotPendingOnly() {
        List<TempBlockWal.SavedBlock> out = new ArrayList<>(pendingCount());
        for (List<TempBlockWal.SavedBlock> deferred : pendingRecovery.values()) {
            out.addAll(deferred);
        }
        return out;
    }

    private static List<TempBlockWal.SavedBlock> appendPending(
            @Nullable List<TempBlockWal.SavedBlock> existing, TempBlockWal.SavedBlock entry
    ) {
        List<TempBlockWal.SavedBlock> next = existing == null ? new ArrayList<>(4) : new ArrayList<>(existing.size() + 1);
        if (existing != null) {
            next.addAll(existing);
        }
        next.add(entry);
        return List.copyOf(next);
    }
}

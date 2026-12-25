package com.aether.gameplay.managedblock;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;

/**
 * Package-private primitive-long bucket attached to an {@code AetherChunk} storing protected
 * managed block entries and active temporary block entries without coordinate boxing.
 */
@ThreadSafe
final class ManagedBlockBucket {

    record ManagedEntry(String ownerId, ManagedBlockService.@Nullable BlockBreakGuard breakGuard) {}

    record TempEntry(
            long token,
            UUID worldId,
            long packedPos,
            int x,
            int y,
            int z,
            String originalData,
            AtomicReference<ResourceScope.@Nullable Registration> expiryTask
    ) {}

    record BreakProbe(boolean temporary, boolean hasManaged, ManagedBlockService.@Nullable BlockBreakGuard guard) {
        static final BreakProbe ALLOWED = new BreakProbe(false, false, null);
        static final BreakProbe TEMPORARY = new BreakProbe(true, false, null);
    }

    record TempComputeResult(TempEntry entry, boolean newlyTracked) {}

    private final StampedLock lock = new StampedLock();
    private @Nullable Long2ObjectOpenHashMap<ManagedEntry> managed;
    private @Nullable Long2ObjectOpenHashMap<TempEntry> temp;
    private volatile int totalCount;
    private boolean retired;

    @HotPath
    boolean isEmpty() {
        return totalCount == 0;
    }

    @HotPath
    boolean contains(long packedPos) {
        if (totalCount == 0) {
            return false;
        }
        long stamp = lock.readLock();
        try {
            return (managed != null && managed.containsKey(packedPos))
                    || (temp != null && temp.containsKey(packedPos));
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @HotPath
    BreakProbe probeBreak(long packedPos) {
        if (totalCount == 0) {
            return BreakProbe.ALLOWED;
        }
        long stamp = lock.readLock();
        try {
            if (temp != null && temp.containsKey(packedPos)) {
                return BreakProbe.TEMPORARY;
            }
            if (managed != null) {
                ManagedEntry entry = managed.get(packedPos);
                if (entry != null) {
                    return new BreakProbe(false, true, entry.breakGuard());
                }
            }
            return BreakProbe.ALLOWED;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    int putManaged(long packedPos, ManagedEntry entry) {
        long stamp = lock.writeLock();
        try {
            if (retired) {
                return -1;
            }
            Long2ObjectOpenHashMap<ManagedEntry> map = managed;
            if (map == null) {
                map = new Long2ObjectOpenHashMap<>(4);
                managed = map;
            }
            boolean added = map.put(packedPos, entry) == null;
            if (added) {
                totalCount++;
                return 1;
            }
            return 0;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    boolean removeManaged(long packedPos, ManagedEntry expected) {
        long stamp = lock.writeLock();
        try {
            Long2ObjectOpenHashMap<ManagedEntry> map = managed;
            if (map == null || map.get(packedPos) != expected) {
                return false;
            }
            map.remove(packedPos);
            totalCount--;
            if (map.isEmpty()) {
                managed = null;
            }
            return true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    int removeByOwner(String ownerId) {
        long stamp = lock.writeLock();
        try {
            Long2ObjectOpenHashMap<ManagedEntry> map = managed;
            if (map == null) {
                return 0;
            }
            int removed = 0;
            var it = map.long2ObjectEntrySet().iterator();
            while (it.hasNext()) {
                if (ownerId.equals(it.next().getValue().ownerId())) {
                    it.remove();
                    removed++;
                }
            }
            if (removed > 0) {
                totalCount -= removed;
                if (map.isEmpty()) {
                    managed = null;
                }
            }
            return removed;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Nullable TempComputeResult putTemp(
            long packedPos, long token, UUID worldId, int x, int y, int z, String originalData,
            List<TempEntry> replacedOut
    ) {
        long stamp = lock.writeLock();
        try {
            if (retired) {
                return null;
            }
            Long2ObjectOpenHashMap<TempEntry> map = temp;
            if (map == null) {
                map = new Long2ObjectOpenHashMap<>(4);
                temp = map;
            }
            TempEntry existing = map.get(packedPos);
            if (existing != null) {
                replacedOut.add(existing);
                TempEntry next = new TempEntry(
                        token, worldId, packedPos, x, y, z, existing.originalData(), new AtomicReference<>()
                );
                map.put(packedPos, next);
                return new TempComputeResult(next, false);
            }
            TempEntry created = new TempEntry(token, worldId, packedPos, x, y, z, originalData, new AtomicReference<>());
            map.put(packedPos, created);
            totalCount++;
            return new TempComputeResult(created, true);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    boolean isCurrentTemp(long packedPos, TempEntry expected) {
        long stamp = lock.readLock();
        try {
            return temp != null && temp.get(packedPos) == expected;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Nullable TempEntry removeTemp(long packedPos) {
        long stamp = lock.writeLock();
        try {
            Long2ObjectOpenHashMap<TempEntry> map = temp;
            if (map == null) {
                return null;
            }
            TempEntry removed = map.remove(packedPos);
            if (removed != null) {
                totalCount--;
                if (map.isEmpty()) {
                    temp = null;
                }
            }
            return removed;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Nullable TempEntry removeTempIfTokenMatches(long packedPos, long expectedToken) {
        long stamp = lock.writeLock();
        try {
            Long2ObjectOpenHashMap<TempEntry> map = temp;
            if (map == null) {
                return null;
            }
            TempEntry current = map.get(packedPos);
            if (current == null || current.token() != expectedToken) {
                return null;
            }
            map.remove(packedPos);
            totalCount--;
            if (map.isEmpty()) {
                temp = null;
            }
            return current;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    void collectTempSnapshots(List<TempBlockWal.SavedBlock> out) {
        long stamp = lock.readLock();
        try {
            Long2ObjectOpenHashMap<TempEntry> map = temp;
            if (map == null) {
                return;
            }
            for (TempEntry entry : map.values()) {
                out.add(new TempBlockWal.SavedBlock(entry.worldId(), entry.packedPos(), entry.originalData()));
            }
        } finally {
            lock.unlockRead(stamp);
        }
    }

    boolean tryRetireIfEmpty() {
        long stamp = lock.writeLock();
        try {
            if (totalCount != 0) {
                return false;
            }
            retired = true;
            return true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    void drainTempAndClearAll(List<TempEntry> tempOut) {
        long stamp = lock.writeLock();
        try {
            if (temp != null) {
                tempOut.addAll(temp.values());
                temp = null;
            }
            managed = null;
            totalCount = 0;
            retired = true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }
}

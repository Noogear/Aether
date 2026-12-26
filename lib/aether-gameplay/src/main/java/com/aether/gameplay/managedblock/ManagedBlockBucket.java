package com.aether.gameplay.managedblock;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private primitive-long bucket attached to an {@code AetherChunk} storing protected
 * managed block entries and active temporary block entries without coordinate boxing.
 * Reads are lock-free over {@link ConcurrentChainedLong2ObjectHashTable}; writes synchronize
 * only to coordinate bucket emptiness and retirement.
 */
@ThreadSafe
final class ManagedBlockBucket {

    static final class ManagedEntry {
        final String ownerId;
        final BreakProbe breakProbe;

        ManagedEntry(String ownerId, ManagedBlockService.@Nullable BlockBreakGuard breakGuard) {
            this.ownerId = ownerId;
            this.breakProbe = breakGuard == null ? BreakProbe.MANAGED_DENY : new BreakProbe(false, true, breakGuard);
        }
    }

    record TempEntry(
            long token,
            UUID worldId,
            long packedPos,
            String originalData,
            AtomicReference<ResourceScope.@Nullable Registration> expiryTask
    ) {}

    record BreakProbe(boolean temporary, boolean hasManaged, ManagedBlockService.@Nullable BlockBreakGuard guard) {
        static final BreakProbe ALLOWED = new BreakProbe(false, false, null);
        static final BreakProbe TEMPORARY = new BreakProbe(true, false, null);
        static final BreakProbe MANAGED_DENY = new BreakProbe(false, true, null);
    }

    record TempComputeResult(TempEntry entry, boolean newlyTracked) {}

    private volatile @Nullable ConcurrentChainedLong2ObjectHashTable<ManagedEntry> managed;
    private volatile @Nullable ConcurrentChainedLong2ObjectHashTable<TempEntry> temp;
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
        ConcurrentChainedLong2ObjectHashTable<ManagedEntry> m = managed;
        if (m != null && m.containsKey(packedPos)) {
            return true;
        }
        ConcurrentChainedLong2ObjectHashTable<TempEntry> t = temp;
        return t != null && t.containsKey(packedPos);
    }

    @HotPath
    BreakProbe probeBreak(long packedPos) {
        if (totalCount == 0) {
            return BreakProbe.ALLOWED;
        }
        ConcurrentChainedLong2ObjectHashTable<TempEntry> t = temp;
        if (t != null && t.containsKey(packedPos)) {
            return BreakProbe.TEMPORARY;
        }
        ConcurrentChainedLong2ObjectHashTable<ManagedEntry> m = managed;
        if (m != null) {
            ManagedEntry entry = m.get(packedPos);
            if (entry != null) {
                return entry.breakProbe;
            }
        }
        return BreakProbe.ALLOWED;
    }

    synchronized int putManaged(long packedPos, ManagedEntry entry) {
        if (retired) {
            return -1;
        }
        ConcurrentChainedLong2ObjectHashTable<ManagedEntry> map = managed;
        if (map == null) {
            map = ConcurrentChainedLong2ObjectHashTable.createWithCapacity(4);
            managed = map;
        }
        boolean added = map.put(packedPos, entry) == null;
        if (added) {
            totalCount++;
            return 1;
        }
        return 0;
    }

    synchronized boolean removeManaged(long packedPos, ManagedEntry expected) {
        ConcurrentChainedLong2ObjectHashTable<ManagedEntry> map = managed;
        if (map == null || map.get(packedPos) != expected) {
            return false;
        }
        map.remove(packedPos);
        if (map.isEmpty()) {
            managed = null;
        }
        totalCount--;
        return true;
    }

    synchronized int removeByOwner(String ownerId) {
        ConcurrentChainedLong2ObjectHashTable<ManagedEntry> map = managed;
        if (map == null) {
            return 0;
        }
        int removed = 0;
        var it = map.entryIterator();
        while (it.hasNext()) {
            var entry = it.next();
            ManagedEntry value = entry.getValue();
            if (value != null && ownerId.equals(value.ownerId)) {
                map.remove(entry.getKey());
                removed++;
            }
        }
        if (removed > 0) {
            if (map.isEmpty()) {
                managed = null;
            }
            totalCount -= removed;
        }
        return removed;
    }

    synchronized @Nullable TempComputeResult putTemp(
            long packedPos, long token, UUID worldId, String originalData,
            List<TempEntry> replacedOut
    ) {
        if (retired) {
            return null;
        }
        ConcurrentChainedLong2ObjectHashTable<TempEntry> map = temp;
        if (map == null) {
            map = ConcurrentChainedLong2ObjectHashTable.createWithCapacity(4);
            temp = map;
        }
        TempEntry existing = map.get(packedPos);
        if (existing != null) {
            replacedOut.add(existing);
            TempEntry next = new TempEntry(
                    token, worldId, packedPos, existing.originalData(), new AtomicReference<>()
            );
            map.put(packedPos, next);
            return new TempComputeResult(next, false);
        }
        TempEntry created = new TempEntry(token, worldId, packedPos, originalData, new AtomicReference<>());
        map.put(packedPos, created);
        totalCount++;
        return new TempComputeResult(created, true);
    }

    @Nullable TempEntry currentTemp(long packedPos) {
        var map = temp;
        return map == null ? null : map.get(packedPos);
    }

    synchronized @Nullable TempEntry removeTemp(long packedPos, long expectedToken) {
        ConcurrentChainedLong2ObjectHashTable<TempEntry> map = temp;
        if (map == null) {
            return null;
        }
        TempEntry current = map.get(packedPos);
        if (current == null || current.token() != expectedToken) {
            return null;
        }
        map.remove(packedPos);
        if (map.isEmpty()) {
            temp = null;
        }
        totalCount--;
        return current;
    }

    synchronized void collectTempSnapshots(List<TempBlockJournal.SavedBlock> out) {
        ConcurrentChainedLong2ObjectHashTable<TempEntry> map = temp;
        if (map == null) {
            return;
        }
        var it = map.valueIterator();
        while (it.hasNext()) {
            TempEntry entry = it.next();
            if (entry != null) {
                out.add(new TempBlockJournal.SavedBlock(entry.worldId(), entry.packedPos(), entry.originalData()));
            }
        }
    }

    synchronized boolean tryRetireIfEmpty() {
        if (retired || totalCount != 0) {
            return false;
        }
        retired = true;
        return true;
    }

    synchronized int drainTempAndClearAll(List<TempEntry> tempOut) {
        int drained = totalCount;
        ConcurrentChainedLong2ObjectHashTable<TempEntry> t = temp;
        if (t != null) {
            var it = t.valueIterator();
            while (it.hasNext()) {
                TempEntry entry = it.next();
                if (entry != null) {
                    tempOut.add(entry);
                }
            }
            t.clear();
            temp = null;
        }
        ConcurrentChainedLong2ObjectHashTable<ManagedEntry> m = managed;
        if (m != null) {
            m.clear();
            managed = null;
        }
        totalCount = 0;
        retired = true;
        return drained;
    }
}

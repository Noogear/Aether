package com.aether.gameplay.managedblock;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private primitive-long bucket attached to an {@code AetherChunk} storing protected
 * managed block entries and active temporary block entries without coordinate boxing.
 * The bucket lock excludes conflicting registrations and coordinates retirement.
 * Container bindings are rare writes. Publish a new map so container lookups never contend
 * with regular block updates or consult a second copy of a binding.
 */
@ThreadSafe
final class ManagedBlockBucket {

    static final class ManagedEntry {
        final String ownerId;
        final BreakProbe breakProbe;
        final boolean container;
        final @Nullable ContainerControl control;
        final org.bukkit.@Nullable World world;
        volatile ContainerBindings.@Nullable Mount mount;

        boolean claims(@Nullable ManagedEntry previous) {
            return previous != null && previous.control == ContainerBindings.SEALED && control != null
                    && control != ContainerBindings.SEALED && previous.ownerId.equals(ownerId);
        }

        ManagedEntry(String ownerId, ManagedBlockService.@Nullable BlockBreakGuard breakGuard, boolean container) {
            this.world = null;
            this.control = null;
            this.container = container;
            this.ownerId = ownerId;
            this.breakProbe = breakGuard == null ? BreakProbe.MANAGED_DENY : new BreakProbe(false, true, breakGuard);
        }

        ManagedEntry(String ownerId, org.bukkit.World world, ContainerControl control) {
            this.world = world;
            this.control = control;
            this.container = true;
            this.ownerId = ownerId;
            this.breakProbe = BreakProbe.MANAGED_DENY;
        }
    }

    record TempEntry(
            long token,
            UUID worldId,
            long packedPos,
            String originalData,
            AtomicReference<ResourceScope.@Nullable Registration> expiryTask
    ) {
        void cancelExpiry() {
            var handle = expiryTask.getAndSet(null);
            if (handle != null) handle.close();
        }
    }

    record BreakProbe(boolean temporary, boolean hasManaged, ManagedBlockService.@Nullable BlockBreakGuard guard) {
        static final BreakProbe ALLOWED = new BreakProbe(false, false, null);
        static final BreakProbe TEMPORARY = new BreakProbe(true, false, null);
        static final BreakProbe MANAGED_DENY = new BreakProbe(false, true, null);
    }

    record TempComputeResult(TempEntry entry, @Nullable TempEntry replaced) {}

    private volatile @Nullable ConcurrentChainedLong2ObjectHashTable<ManagedEntry> managed;
    private volatile @Nullable ConcurrentChainedLong2ObjectHashTable<TempEntry> temp;
    private volatile @Nullable Long2ObjectOpenHashMap<ManagedEntry> containers;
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
        return (t != null && t.containsKey(packedPos)) || container(packedPos);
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
        return container(packedPos) ? BreakProbe.MANAGED_DENY : BreakProbe.ALLOWED;
    }

    @HotPath
    boolean container(long pos) {
        var snapshot = containers;
        return snapshot != null && snapshot.containsKey(pos);
    }

    @Nullable ManagedEntry containerAt(long pos) {
        var snapshot = containers;
        return snapshot == null ? null : snapshot.get(pos);
    }

    @Nullable Long2ObjectOpenHashMap<ManagedEntry> containerSnapshot() { return containers; }

    void forEachContainer(java.util.function.Consumer<it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<ManagedEntry>> action) {
        var snapshot = containers;
        if (snapshot != null) snapshot.long2ObjectEntrySet().fastForEach(action);
    }

    synchronized @Nullable ManagedEntry seal(long pos, ManagedEntry entry) {
        var current = containers;
        if (current == null || current.get(pos) != entry) return null;
        entry.control.automation().update(com.aether.engine.item.ContainerPolicy.Flow.CLOSED);
        var next = current.clone();
        var reservation = new ManagedEntry(entry.ownerId, entry.world, ContainerBindings.SEALED);
        next.put(pos, reservation);
        containers = next;
        return reservation;
    }

    synchronized int putManaged(long packedPos, ManagedEntry entry) {
        if (retired) {
            return -1;
        }
        var map = managed;
        if (entry.container) return putContainer(packedPos, entry);
        if (container(packedPos)) throw new IllegalStateException("Exclusive managed container already bound");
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

    private int putContainer(long pos, ManagedEntry entry) {
        var previous = containerAt(pos);
        if (entry.control == ContainerBindings.SEALED && previous != null) return 0;
        var map = managed;
        if ((previous != null && !entry.claims(previous)) || (map != null && map.containsKey(pos))) {
            throw new IllegalStateException("Exclusive managed container already bound");
        }
        var current = containers;
        var next = current == null ? new Long2ObjectOpenHashMap<ManagedEntry>(2) : current.clone();
        next.put(pos, entry);
        containers = next;
        if (previous != null) return 0;
        totalCount++;
        return 1;
    }

    synchronized boolean removeManaged(long packedPos, ManagedEntry expected) {
        if (expected.container) {
            var current = containers;
            if (current == null || current.get(packedPos) != expected) return false;
            var next = current.clone();
            next.remove(packedPos);
            containers = next.isEmpty() ? null : next;
            totalCount--;
            return true;
        }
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
        int removed = removeBlocksByOwner(ownerId);
        var current = containers;
        if (current != null) {
            var next = current.clone();
            if (next.values().removeIf(entry -> entry.control == null && ownerId.equals(entry.ownerId))) {
                containers = next.isEmpty() ? null : next;
                removed += current.size() - next.size();
            }
        }
        totalCount -= removed;
        return removed;
    }

    private int removeBlocksByOwner(String ownerId) {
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
        if (map.isEmpty()) managed = null;
        return removed;
    }

    synchronized @Nullable TempComputeResult putTemp(
            long packedPos, long token, UUID worldId, String originalData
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
        var next = new TempEntry(token, worldId, packedPos,
                existing == null ? originalData : existing.originalData(), new AtomicReference<>());
        map.put(packedPos, next);
        if (existing == null) totalCount++;
        return new TempComputeResult(next, existing);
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
        containers = null;
        totalCount = 0;
        retired = true;
        return drained;
    }
}

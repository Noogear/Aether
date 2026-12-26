package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Package-private viewer membership, visibility filter, linearizable per-viewer quota counters,
 * and viewer-sync deadband state for {@link ManagedScene}.
 */
@ThreadSafe
final class SceneViewerState {

    static final double EXIT_HYSTERESIS_BLOCKS = 6.0D;
    private static final double VIEWER_SYNC_DEADBAND_SQ = 4.0D;

    static final class ViewerEntry {
        static final int TIER_NEAR = 0;
        static final int TIER_FAR_SYNCED = 1;
        static final int TIER_FAR_NEEDS_RESYNC = 2;

        private final UUID playerId;
        private final Player player;
        private final Object connection;
        private volatile @Nullable String quotaGroup;
        private volatile boolean ready;
        private volatile int lodTier = TIER_NEAR;

        ViewerEntry(UUID pid, Player p, Object c, boolean ready) {
            this.playerId = pid;
            this.player = p;
            this.connection = c;
            this.ready = ready;
        }

        UUID playerId() { return playerId; }
        Player player() { return player; }
        Object connection() { return connection; }
        @Nullable String quotaGroup() { return quotaGroup; }
        void setQuotaGroup(@Nullable String group) { this.quotaGroup = group; }
        @Nullable String takeQuotaGroup() {
            String prev = this.quotaGroup;
            this.quotaGroup = null;
            return prev;
        }
        boolean isReady() { return ready; }
        void markReady() { this.ready = true; }
        int lodTier() { return lodTier; }
        void setLodTier(int tier) { this.lodTier = tier; }
    }

    private final double viewRadiusBlocks;
    private final double viewRadiusSq;
    private final double exitRadiusSq;
    private final ConcurrentHashMap<UUID, ViewerEntry> viewers = new ConcurrentHashMap<>(8);

    private volatile @Nullable Predicate<Player> visibilityFilter;
    private double lastSyncX;
    private double lastSyncZ;
    private long lastSyncTopology = Long.MIN_VALUE;

    SceneViewerState(double viewRadiusBlocks) {
        this.viewRadiusBlocks = viewRadiusBlocks;
        this.viewRadiusSq = viewRadiusBlocks * viewRadiusBlocks;
        double exitRadius = viewRadiusBlocks + EXIT_HYSTERESIS_BLOCKS;
        this.exitRadiusSq = exitRadius * exitRadius;
    }

    double viewRadiusBlocks() { return viewRadiusBlocks; }
    int count() { return viewers.size(); }
    boolean isEmpty() { return viewers.isEmpty(); }
    Collection<ViewerEntry> entries() { return viewers.values(); }
    boolean contains(UUID playerId) { return viewers.containsKey(playerId); }

    boolean remove(UUID playerId, ViewerEntry expected) {
        return viewers.remove(playerId, expected);
    }

    record PendingUnpinned(ManagedScene scene, ViewerEntry entry, long epochBefore) {}

    enum Reconcile { CHECK, FORGET, EVICT }

    static final class ViewerVisibility {
        volatile @Nullable UUID ownerId;
        volatile long syncedPolicyVersion;
        final Map<ManagedScene, ViewerEntry> visibleScenes = new ConcurrentHashMap<>();
        final Map<ShardedEventLoop, Map<ManagedScene, Reconcile>> pending = new IdentityHashMap<>(2);
        final Refresh reconcile = new Refresh();
        private final Object quotaLock = new Object();
        private final Object2IntOpenHashMap<String> groupCounts = new Object2IntOpenHashMap<>(4);

        boolean recordVisibleWithQuota(ManagedScene scene, ViewerEntry entry, @Nullable String group, int cap) {
            if (group == null) {
                synchronized (quotaLock) {
                    return visibleScenes.putIfAbsent(scene, entry) == null;
                }
            }
            synchronized (quotaLock) {
                int current = groupCounts.getInt(group);
                if (current >= cap) return false;
                if (visibleScenes.putIfAbsent(scene, entry) != null) return false;
                entry.setQuotaGroup(group);
                groupCounts.put(group, current + 1);
                return true;
            }
        }

        boolean unrecordVisible(ManagedScene scene, ViewerEntry entry) {
            synchronized (quotaLock) {
                if (!visibleScenes.remove(scene, entry)) return false;
                String group = entry.takeQuotaGroup();
                if (group != null) decrementLocked(group);
                return true;
            }
        }

        int quotaCount(String group) {
            synchronized (quotaLock) {
                return groupCounts.getInt(group);
            }
        }

        boolean hasCountedGroups() {
            synchronized (quotaLock) {
                return !groupCounts.isEmpty();
            }
        }

        void resyncQuotas(UUID playerId, SceneQuotaTracker quotas, long targetVersion) {
            synchronized (quotaLock) {
                if (syncedPolicyVersion == targetVersion) return;
                groupCounts.clear();
                for (Map.Entry<ManagedScene, ViewerEntry> item : visibleScenes.entrySet()) {
                    String group = quotas.resolveCountedGroup(item.getKey(), playerId);
                    item.getValue().setQuotaGroup(group);
                    if (group != null) groupCounts.addTo(group, 1);
                }
                syncedPolicyVersion = targetVersion;
            }
        }

        void clearAll() {
            synchronized (quotaLock) {
                visibleScenes.clear();
                groupCounts.clear();
            }
        }

        boolean detach(UUID id, ManagedScene scene) {
            ViewerEntry expected;
            synchronized (quotaLock) {
                expected = visibleScenes.remove(scene);
                if (expected == null) return false;
                String group = expected.takeQuotaGroup();
                if (group != null) decrementLocked(group);
            }
            return scene.viewers().remove(id, expected);
        }

        boolean enqueuePending(ShardedEventLoop shard, ManagedScene scene, Reconcile request) {
            synchronized (pending) {
                var batch = pending.get(shard);
                if (batch != null) {
                    var previous = batch.get(scene);
                    if (previous == null || request.ordinal() > previous.ordinal()) batch.put(scene, request);
                    return false;
                }
                batch = new IdentityHashMap<>(4);
                batch.put(scene, request);
                pending.put(shard, batch);
                return true;
            }
        }

        @Nullable Map<ManagedScene, Reconcile> takePending(ShardedEventLoop shard) {
            synchronized (pending) {
                return pending.remove(shard);
            }
        }

        private void decrementLocked(String group) {
            int current = groupCounts.getInt(group);
            if (current <= 1) groupCounts.removeInt(group);
            else groupCounts.put(group, current - 1);
        }
    }

    static final class ClaimBatch {
        final List<Packet<? super ClientGamePacketListener>> spawnBatch = new ArrayList<>(4);
        @Nullable List<PendingUnpinned> unpinned;

        boolean claimLocal(
                ManagedScene scene, UUID playerId, ViewerVisibility state, SceneQuotaTracker quotas,
                Player player, Object readyConn, double px, double pz, boolean pinnedLocal
        ) {
            quotas.syncViewerIfStale(playerId, state);
            String countedGroup = quotas.resolveCountedGroup(scene, playerId);
            int cap = quotas.capOf(countedGroup);
            if (countedGroup != null && cap >= 0 && state.quotaCount(countedGroup) >= cap) return false;
            long epochBefore = pinnedLocal ? 0L : scene.mutationEpoch();
            ViewerEntry entry = scene.tryAddViewer(playerId, player, readyConn, pinnedLocal);
            if (entry == null) return true;
            if (!state.recordVisibleWithQuota(scene, entry, cap >= 0 ? countedGroup : null, cap)) {
                scene.viewers().remove(playerId, entry);
                return countedGroup == null || cap < 0 || state.quotaCount(countedGroup) < cap;
            }
            scene.classifyNewViewer(entry, px, pz);
            scene.appendSpawnPackets(spawnBatch);
            if (!pinnedLocal) {
                if (unpinned == null) unpinned = new ArrayList<>(2);
                unpinned.add(new PendingUnpinned(scene, entry, epochBefore));
            }
            return true;
        }
    }

    static @Nullable List<Packet<? super ClientGamePacketListener>> finalizeUnpinnedSpawns(
            UUID playerId, ViewerVisibility state, List<PendingUnpinned> unpinned
    ) {
        List<Packet<? super ClientGamePacketListener>> resync = null;
        for (int i = 0, n = unpinned.size(); i < n; i++) {
            PendingUnpinned p = unpinned.get(i);
            if (!p.scene().isAlive()) {
                state.unrecordVisible(p.scene(), p.entry());
                p.scene().viewers().remove(playerId, p.entry());
                if (resync == null) resync = new ArrayList<>(4);
                resync.add(new ClientboundRemoveEntitiesPacket(p.scene().rawEntityIds()));
                continue;
            }
            p.entry().markReady();
            if (p.scene().mutationEpoch() != p.epochBefore()) {
                if (resync == null) resync = new ArrayList<>(4);
                p.scene().appendResyncPackets(resync);
            }
        }
        return resync;
    }

    @Nullable ViewerEntry tryAdd(
            AtomicBoolean alive, UUID playerId, Player player, Object connection, boolean initiallyReady
    ) {
        if (!alive.get()) return null;
        ViewerEntry entry = new ViewerEntry(playerId, player, connection, initiallyReady);
        if (viewers.putIfAbsent(playerId, entry) != null) return null;
        if (!alive.get()) {
            viewers.remove(playerId, entry);
            return null;
        }
        return entry;
    }

    List<ViewerEntry> drainAll() {
        List<ViewerEntry> drained = new ArrayList<>(viewers.size());
        for (UUID id : viewers.keySet()) {
            ViewerEntry removed = viewers.remove(id);
            if (removed != null) drained.add(removed);
        }
        return drained;
    }

    void setFilter(@Nullable Predicate<Player> filter) { this.visibilityFilter = filter; }

    boolean canSeeAt(boolean alive, double sceneX, double sceneZ, Player player, double px, double pz) {
        return checkEligibility(alive, sceneX, sceneZ, player, px, pz, viewRadiusSq);
    }

    boolean canRetainAt(boolean alive, double sceneX, double sceneZ, Player player, double px, double pz) {
        return checkEligibility(alive, sceneX, sceneZ, player, px, pz, exitRadiusSq);
    }

    void markSynced(double sceneX, double sceneZ, long topology) {
        this.lastSyncX = sceneX;
        this.lastSyncZ = sceneZ;
        this.lastSyncTopology = topology;
    }

    boolean canShortCircuitSync(double sceneX, double sceneZ, long topology) {
        if (topology != lastSyncTopology) return false;
        double dx = sceneX - lastSyncX;
        double dz = sceneZ - lastSyncZ;
        return dx * dx + dz * dz < VIEWER_SYNC_DEADBAND_SQ;
    }

    private boolean checkEligibility(
            boolean alive, double sx, double sz, Player player, double px, double pz, double maxDistSq
    ) {
        if (!alive || !player.isOnline()) return false;
        double dx = px - sx;
        double dz = pz - sz;
        if (dx * dx + dz * dz > maxDistSq) return false;
        Predicate<Player> filter = this.visibilityFilter;
        return filter == null || filter.test(player);
    }

    java.util.Set<UUID> ids() { return java.util.Set.copyOf(viewers.keySet()); }
}

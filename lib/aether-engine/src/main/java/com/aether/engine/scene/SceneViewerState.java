package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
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
 * Package-private viewer membership, visibility filter, and viewer-sync deadband state for {@link ManagedScene}.
 * Isolates concurrent viewer tracking from entity packet encoding and layout mutations.
 */
@ThreadSafe
final class SceneViewerState {

    static final double EXIT_HYSTERESIS_BLOCKS = 6.0D;
    private static final double VIEWER_SYNC_DEADBAND_SQ = 4.0D;

    private final double viewRadiusBlocks;
    private final double viewRadiusSq;
    private final double exitRadiusSq;
    private final ConcurrentHashMap<UUID, ManagedScene.ViewerEntry> viewers = new ConcurrentHashMap<>(8);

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

    double viewRadiusBlocks() {
        return viewRadiusBlocks;
    }

    int count() {
        return viewers.size();
    }

    boolean isEmpty() {
        return viewers.isEmpty();
    }

    Collection<ManagedScene.ViewerEntry> entries() {
        return viewers.values();
    }

    boolean contains(UUID playerId) {
        return viewers.containsKey(playerId);
    }

    boolean remove(UUID playerId, ManagedScene.ViewerEntry expected) {
        return viewers.remove(playerId, expected);
    }

    record PendingUnpinned(ManagedScene scene, ManagedScene.ViewerEntry entry, long epochBefore) {}

    static final class ViewerVisibility {
        volatile @Nullable UUID ownerId;
        final Map<ManagedScene, ManagedScene.ViewerEntry> visibleScenes = new ConcurrentHashMap<>();
        final Map<ShardedEventLoop, Map<ManagedScene, Boolean>> pending = new IdentityHashMap<>(2);
        final AtomicBoolean reconcilePending = new AtomicBoolean(false);

        boolean detach(UUID id, ManagedScene scene) {
            var expected = visibleScenes.remove(scene);
            return expected != null && scene.viewers().remove(id, expected);
        }

        boolean enqueuePending(ShardedEventLoop shard, ManagedScene scene, boolean forgotten) {
            synchronized (pending) {
                var batch = pending.get(shard);
                if (batch != null) {
                    if (forgotten) batch.put(scene, true);
                    else batch.putIfAbsent(scene, false);
                    return false;
                }
                batch = new IdentityHashMap<>(4);
                batch.put(scene, forgotten);
                pending.put(shard, batch);
                return true;
            }
        }

        @Nullable Map<ManagedScene, Boolean> takePending(ShardedEventLoop shard) {
            synchronized (pending) {
                return pending.remove(shard);
            }
        }
    }

    static final class ClaimBatch {
        final List<Packet<? super ClientGamePacketListener>> spawnBatch = new ArrayList<>(4);
        @Nullable List<PendingUnpinned> unpinned;

        void claimLocal(
                ManagedScene scene, UUID playerId, Map<ManagedScene, ManagedScene.ViewerEntry> visibleScenes,
                Player player, Object readyConn, boolean pinnedLocal
        ) {
            long epochBefore = pinnedLocal ? 0L : scene.mutationEpoch();
            ManagedScene.ViewerEntry entry = scene.tryAddViewer(playerId, player, readyConn, pinnedLocal);
            if (entry == null) return;
            visibleScenes.put(scene, entry);
            scene.appendSpawnPackets(spawnBatch);
            if (!pinnedLocal) {
                if (unpinned == null) unpinned = new ArrayList<>(2);
                unpinned.add(new PendingUnpinned(scene, entry, epochBefore));
            }
        }
    }

    static @Nullable List<Packet<? super ClientGamePacketListener>> finalizeUnpinnedSpawns(
            UUID playerId, Map<ManagedScene, ManagedScene.ViewerEntry> visibleScenes, List<PendingUnpinned> unpinned
    ) {
        List<Packet<? super ClientGamePacketListener>> resync = null;
        for (int i = 0, n = unpinned.size(); i < n; i++) {
            PendingUnpinned p = unpinned.get(i);
            if (!p.scene().isAlive()) {
                visibleScenes.remove(p.scene(), p.entry());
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

    ManagedScene.@Nullable ViewerEntry tryAdd(
            AtomicBoolean alive, UUID playerId, Player player, Object connection, boolean initiallyReady
    ) {
        if (!alive.get()) return null;
        ManagedScene.ViewerEntry entry = new ManagedScene.ViewerEntry(playerId, player, connection, initiallyReady);
        if (viewers.putIfAbsent(playerId, entry) != null) return null;
        if (!alive.get()) {
            viewers.remove(playerId, entry);
            return null;
        }
        return entry;
    }

    List<ManagedScene.ViewerEntry> drainAll() {
        List<ManagedScene.ViewerEntry> drained = new ArrayList<>(viewers.size());
        for (UUID id : viewers.keySet()) {
            ManagedScene.ViewerEntry removed = viewers.remove(id);
            if (removed != null) drained.add(removed);
        }
        return drained;
    }

    void setFilter(@Nullable Predicate<Player> filter) {
        this.visibilityFilter = filter;
    }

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

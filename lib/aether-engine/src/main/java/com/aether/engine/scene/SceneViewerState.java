package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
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

    boolean remove(UUID playerId) {
        return viewers.remove(playerId) != null;
    }

    boolean tryAdd(AtomicBoolean alive, UUID playerId, Player player, @Nullable Connection connection) {
        if (!alive.get()) return false;
        ManagedScene.ViewerEntry entry = new ManagedScene.ViewerEntry(playerId, player, connection);
        if (viewers.putIfAbsent(playerId, entry) != null) return false;
        if (!alive.get()) {
            viewers.remove(playerId, entry);
            return false;
        }
        return true;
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
            boolean alive, double sceneX, double sceneZ, Player player, double px, double pz, double maxDistSq
    ) {
        if (!alive || !player.isOnline()) return false;
        double dx = px - sceneX;
        double dz = pz - sceneZ;
        if (dx * dx + dz * dz > maxDistSq) return false;
        Predicate<Player> filter = this.visibilityFilter;
        return filter == null || filter.test(player);
    }
}

package com.aether.engine.scene;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free Folia-safe scene chunk index and per-player viewer reconciler backed by the shared
 * {@link SpatialTrackAccess} ({@code PlayerSpatialService}) and Moonrise {@link ConcurrentChainedLong2ObjectHashTable}.
 */
@HotPath
@ThreadSafe
final class SceneTracker implements PlayerPacketObserver {

    private static final int DEFAULT_SCAN_CHUNK_RADIUS = 3;
    private static final int MAX_SCAN_CHUNK_RADIUS = 10;

    private final SceneDelivery delivery;
    private final SpatialTrackAccess spatial;
    private final ShardedEventLoopGroup loops;
    private final Map<UUID, ConcurrentChainedLong2ObjectHashTable<Set<ManagedScene>>> worlds = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicInteger> worldMaxChunkRadius = new ConcurrentHashMap<>();
    private final Map<UUID, ViewerVisibility> viewerStates = new ConcurrentHashMap<>();

    SceneTracker(SceneDelivery delivery, SpatialTrackAccess spatial) {
        this.delivery = delivery;
        this.spatial = spatial;
        this.loops = spatial.eventLoops();
    }

    void addScene(ManagedScene scene) {
        recordChunkRadius(scene.worldId(), scene.viewRadiusBlocks());
        bucketOf(scene.worldId(), scene.chunkKey(), true).add(scene);
    }

    void removeScene(ManagedScene scene) {
        Set<ManagedScene> bucket = bucketOf(scene.worldId(), scene.chunkKey(), false);
        if (bucket != null) bucket.remove(scene);
    }

    void relocateScene(ManagedScene scene, long prevChunk, long nextChunk) {
        Set<ManagedScene> oldBucket = bucketOf(scene.worldId(), prevChunk, false);
        if (oldBucket != null) oldBucket.remove(scene);
        bucketOf(scene.worldId(), nextChunk, true).add(scene);
    }

    void recordVisibleScene(UUID playerId, ManagedScene scene) {
        viewerState(playerId).visibleScenes.add(scene);
    }

    void unrecordVisibleScene(UUID playerId, ManagedScene scene) {
        ViewerVisibility state = viewerStates.get(playerId);
        if (state != null) state.visibleScenes.remove(scene);
    }

    void clear() {
        for (ViewerVisibility state : viewerStates.values()) {
            state.visibleScenes.clear();
        }
        viewerStates.clear();
        worlds.clear();
        worldMaxChunkRadius.clear();
    }

    @Override
    public void onPlayerWorldReset(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId) {
        ViewerVisibility state = viewerStates.get(playerId);
        if (state != null) {
            loops.executeFor(playerId, () -> detachAllVisible(playerId, state));
        }
    }

    @Override
    public void onPlayerChunkSent(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, int cx, int cz) {
        long chunkKey = PackedPos.packChunk(cx, cz);
        loops.executeFor(playerId, () -> handleChunkSent(playerId, worldId, chunkKey));
    }

    @Override
    public void onPlayerChunkForgotten(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, int cx, int cz) {
        long chunkKey = PackedPos.packChunk(cx, cz);
        loops.executeFor(playerId, () -> handleChunkForgotten(playerId, worldId, chunkKey));
    }

    @Override
    public void onPlayerPosition(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, double x, double y, double z) {
        ViewerVisibility state = viewerState(playerId);
        if (state.reconcilePending.compareAndSet(false, true)) {
            loops.executeFor(playerId, () -> {
                state.reconcilePending.set(false);
                reconcilePlayerPosition(playerId, state);
            });
        }
    }

    @Override
    public void onPlayerDisconnected(UUID playerId) {
        ViewerVisibility removed = viewerStates.remove(playerId);
        if (removed != null) {
            loops.executeFor(playerId, () -> detachAllVisible(playerId, removed));
        }
    }

    private void detachAllVisible(UUID playerId, ViewerVisibility state) {
        for (ManagedScene scene : List.copyOf(state.visibleScenes)) {
            state.visibleScenes.remove(scene);
            scene.tryRemoveViewer(playerId);
        }
    }

    private void handleChunkSent(UUID playerId, UUID worldId, long chunkKey) {
        Set<ManagedScene> bucket = bucketOf(worldId, chunkKey, false);
        if (bucket == null || bucket.isEmpty()) return;
        Player player = spatial.playerOf(playerId);
        Connection conn = spatial.connectionOf(playerId);
        if (player == null || !delivery.isReady(player, conn)) return;
        double px = spatial.resolveX(playerId, player);
        double pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;

        ViewerVisibility state = viewerState(playerId);
        List<Packet<? super ClientGamePacketListener>> spawnBatch = new ArrayList<>();
        collectEligibleFromBucket(playerId, state, player, conn, px, pz, bucket, spawnBatch);
        if (!spawnBatch.isEmpty()) delivery.sendBundle(player, conn, spawnBatch);
    }

    private void handleChunkForgotten(UUID playerId, UUID worldId, long chunkKey) {
        Set<ManagedScene> bucket = bucketOf(worldId, chunkKey, false);
        if (bucket == null || bucket.isEmpty()) return;
        ViewerVisibility state = viewerStates.get(playerId);
        IntArrayList removeIds = new IntArrayList(4);
        for (ManagedScene scene : bucket) {
            if (scene.tryRemoveViewer(playerId)) {
                if (state != null) state.visibleScenes.remove(scene);
                scene.appendRemoveIds(removeIds);
            }
        }
        Player player = spatial.playerOf(playerId);
        if (!removeIds.isEmpty() && player != null) {
            delivery.sendSingle(player, spatial.connectionOf(playerId), SceneMetadataCodec.buildRemovePacket(removeIds));
        }
    }

    private void reconcilePlayerPosition(UUID playerId, ViewerVisibility state) {
        UUID worldId = spatial.worldIdOf(playerId);
        Player player = spatial.playerOf(playerId);
        if (worldId == null || player == null) return;
        double px = spatial.resolveX(playerId, player);
        double pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        Connection conn = spatial.connectionOf(playerId);
        boolean ready = delivery.isReady(player, conn);
        evictOutOfRangeScenes(playerId, state, player, conn, worldId, px, pz, ready);
        if (ready) scanNearbyChunks(playerId, state, player, conn, worldId, px, pz);
    }

    private void evictOutOfRangeScenes(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            UUID worldId, double px, double pz, boolean sendPackets
    ) {
        IntArrayList removeIds = null;
        for (ManagedScene scene : List.copyOf(state.visibleScenes)) {
            boolean valid = scene.isAlive()
                    && worldId.equals(scene.worldId())
                    && spatial.hasSentChunk(playerId, player, worldId, scene.chunkKey())
                    && scene.canRetainViewerAt(player, px, pz);
            if (valid) continue;
            state.visibleScenes.remove(scene);
            if (scene.tryRemoveViewer(playerId) && sendPackets) {
                if (removeIds == null) removeIds = new IntArrayList(4);
                scene.appendRemoveIds(removeIds);
            }
        }
        if (removeIds != null && !removeIds.isEmpty()) {
            delivery.sendSingle(player, conn, SceneMetadataCodec.buildRemovePacket(removeIds));
        }
    }

    private void scanNearbyChunks(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            UUID worldId, double px, double pz
    ) {
        ConcurrentChainedLong2ObjectHashTable<Set<ManagedScene>> table = worlds.get(worldId);
        if (table == null || table.isEmpty()) return;
        int centerCx = ((int) Math.floor(px)) >> 4;
        int centerCz = ((int) Math.floor(pz)) >> 4;
        int scanRadius = scanChunkRadiusFor(worldId);
        List<Packet<? super ClientGamePacketListener>> spawnBatch = new ArrayList<>(4);

        for (int dx = -scanRadius; dx <= scanRadius; dx++) {
            for (int dz = -scanRadius; dz <= scanRadius; dz++) {
                long chunkKey = PackedPos.packChunk(centerCx + dx, centerCz + dz);
                Set<ManagedScene> bucket = table.get(chunkKey);
                if (bucket != null && !bucket.isEmpty() && spatial.hasSentChunk(playerId, player, worldId, chunkKey)) {
                    collectEligibleFromBucket(playerId, state, player, conn, px, pz, bucket, spawnBatch);
                }
            }
        }
        if (!spawnBatch.isEmpty()) delivery.sendBundle(player, conn, spawnBatch);
    }

    private static void collectEligibleFromBucket(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            double px, double pz, Set<ManagedScene> bucket, List<Packet<? super ClientGamePacketListener>> out
    ) {
        for (ManagedScene scene : bucket) {
            if (!scene.hasViewer(playerId) && scene.canSeeAt(player, px, pz)
                    && scene.tryAddViewer(playerId, player, conn)) {
                state.visibleScenes.add(scene);
                scene.appendSpawnPackets(out);
            }
        }
    }

    private ViewerVisibility viewerState(UUID playerId) {
        return viewerStates.computeIfAbsent(playerId, ignored -> new ViewerVisibility());
    }

    private @Nullable Set<ManagedScene> bucketOf(UUID worldId, long chunkKey, boolean create) {
        ConcurrentChainedLong2ObjectHashTable<Set<ManagedScene>> table = create
                ? worlds.computeIfAbsent(worldId, ignored -> new ConcurrentChainedLong2ObjectHashTable<>())
                : worlds.get(worldId);
        if (table == null) return null;
        Set<ManagedScene> set = table.get(chunkKey);
        if (set == null && create) {
            set = ConcurrentHashMap.newKeySet();
            Set<ManagedScene> raced = table.putIfAbsent(chunkKey, set);
            if (raced != null) set = raced;
        }
        return set;
    }

    private void recordChunkRadius(UUID worldId, double viewRadiusBlocks) {
        int chunks = Math.min(MAX_SCAN_CHUNK_RADIUS, Math.max(DEFAULT_SCAN_CHUNK_RADIUS, ((int) Math.ceil(viewRadiusBlocks / 16.0D)) + 1));
        worldMaxChunkRadius.computeIfAbsent(worldId, ignored -> new AtomicInteger(DEFAULT_SCAN_CHUNK_RADIUS))
                .accumulateAndGet(chunks, Math::max);
    }

    private int scanChunkRadiusFor(UUID worldId) {
        AtomicInteger counter = worldMaxChunkRadius.get(worldId);
        return counter != null ? counter.get() : DEFAULT_SCAN_CHUNK_RADIUS;
    }

    private static final class ViewerVisibility {
        final Set<ManagedScene> visibleScenes = ConcurrentHashMap.newKeySet();
        final AtomicBoolean reconcilePending = new AtomicBoolean(false);
    }
}

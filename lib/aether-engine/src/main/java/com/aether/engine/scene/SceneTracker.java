package com.aether.engine.scene;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.ChunkBucketGrid;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lock-free Folia-safe scene chunk index and per-player viewer reconciler backed by the shared
 * {@link SpatialTrackAccess} ({@code PlayerSpatialService}) and {@link ChunkBucketGrid}.
 */
@HotPath
@ThreadSafe
final class SceneTracker implements PlayerPacketObserver {

    private static final double LONG_RANGE_THRESHOLD_BLOCKS = 64.0D;

    private final SceneDelivery delivery;
    private final SpatialTrackAccess spatial;
    private final SessionRegistry sessions;
    private final SessionKey<ViewerVisibility> viewerKey;
    private final ShardedEventLoopGroup loops;
    private final ChunkBucketGrid<ManagedScene> grid = new ChunkBucketGrid<>();
    private final Map<UUID, Set<ManagedScene>> longRangeScenes = new ConcurrentHashMap<>();
    private final Map<UUID, SceneRadiusHistogram> worldRadii = new ConcurrentHashMap<>();

    SceneTracker(SceneDelivery delivery, SpatialTrackAccess spatial, SessionRegistry sessions) {
        this.delivery = delivery;
        this.spatial = spatial;
        this.sessions = sessions;
        this.loops = spatial.eventLoops();
        this.viewerKey = sessions.keys().register(
                "aether:scene_viewer",
                _ -> new ViewerVisibility(),
                this::detachVisibilityState,
                false
        );
    }

    void addScene(ManagedScene scene) {
        double radius = scene.viewers().viewRadiusBlocks();
        if (radius > LONG_RANGE_THRESHOLD_BLOCKS) {
            longRangeScenes.computeIfAbsent(scene.worldId(), ignored -> ConcurrentHashMap.newKeySet()).add(scene);
        } else {
            worldRadii.computeIfAbsent(scene.worldId(), ignored -> new SceneRadiusHistogram())
                    .increment(SceneRadiusHistogram.chunkRadiusOf(radius));
        }
        grid.add(scene.worldId(), scene.chunkKey(), scene);
    }

    void removeScene(ManagedScene scene) {
        grid.remove(scene.worldId(), scene.chunkKey(), scene);
        double radius = scene.viewers().viewRadiusBlocks();
        if (radius > LONG_RANGE_THRESHOLD_BLOCKS) {
            Set<ManagedScene> set = longRangeScenes.get(scene.worldId());
            if (set != null) {
                set.remove(scene);
                if (set.isEmpty()) longRangeScenes.remove(scene.worldId(), set);
            }
            return;
        }
        SceneRadiusHistogram hist = worldRadii.get(scene.worldId());
        if (hist != null) hist.decrement(SceneRadiusHistogram.chunkRadiusOf(radius));
    }

    void relocateScene(ManagedScene scene, long prevChunk, long nextChunk) {
        grid.relocate(scene.worldId(), prevChunk, nextChunk, scene);
    }

    void removeWorld(UUID worldId) {
        grid.removeWorld(worldId);
        longRangeScenes.remove(worldId);
        worldRadii.remove(worldId);
    }

    boolean recordVisibleScene(ManagedScene.ViewerEntry entry, ManagedScene scene) {
        UUID id = entry.playerId();
        ViewerVisibility state = viewerState(id);
        state.visibleScenes.put(scene, entry);
        if (currentViewerState(id) == state && spatial.playerOf(id) == entry.player()) return true;
        state.visibleScenes.remove(scene, entry);
        scene.viewers().remove(id, entry);
        if (!spatial.isTracked(id)) removeViewerState(id, state);
        return false;
    }

    void unrecordVisibleScene(ManagedScene.ViewerEntry entry, ManagedScene scene) {
        ViewerVisibility state = currentViewerState(entry.playerId());
        if (state != null) state.visibleScenes.remove(scene, entry);
    }

    void clear() {
        for (AetherSession session : sessions.onlineSnapshot()) {
            ViewerVisibility state = session.remove(viewerKey);
            if (state != null) state.visibleScenes.clear();
        }
        sessions.keys().unregister(viewerKey);
        grid.clear();
        longRangeScenes.clear();
        worldRadii.clear();
    }

    @Override public void onPlayerWorldReset(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid) {
        onPlayerDisconnected(playerId);
    }
    @Override public void onPlayerChunkSent(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid, int cx, int cz) {
        long key = PackedPos.packChunk(cx, cz);
        Set<ManagedScene> scenes = grid.bucketSet(wid, key);
        if (scenes == null || scenes.isEmpty()) return;
        ViewerVisibility state = viewerState(playerId);
        loops.executeFor(playerId, () -> {
            if (currentViewerState(playerId) == state) handleChunkSent(playerId, state, wid, scenes);
        });
    }
    @Override public void onPlayerChunkForgotten(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid, int cx, int cz) {
        long key = PackedPos.packChunk(cx, cz);
        Set<ManagedScene> scenes = grid.bucketSet(wid, key);
        if (scenes == null || scenes.isEmpty()) return;
        ViewerVisibility state = currentViewerState(playerId);
        if (state != null) loops.executeFor(playerId, () -> {
            if (currentViewerState(playerId) == state) handleChunkForgotten(playerId, state, wid, scenes);
        });
    }
    @Override public void onPlayerPosition(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid, double x, double y, double z) {
        refreshViewer(playerId);
    }

    void refreshViewer(UUID playerId) {
        ViewerVisibility state = viewerState(playerId);
        if (state.reconcilePending.compareAndSet(false, true)) {
            loops.executeFor(playerId, () -> {
                state.reconcilePending.set(false);
                reconcilePlayerPosition(playerId, state);
            });
        }
    }
    @Override public void onPlayerDisconnected(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        ViewerVisibility removed = session != null ? session.remove(viewerKey) : null;
        if (removed != null) detachVisibilityState(removed);
    }

    private void detachVisibilityState(ViewerVisibility state) {
        UUID ownerId = state.ownerId;
        if (ownerId != null && !state.visibleScenes.isEmpty()) {
            loops.executeFor(ownerId, () -> detachAllVisible(ownerId, state));
        }
    }

    private void detachAllVisible(UUID playerId, ViewerVisibility state) {
        for (ManagedScene scene : state.visibleScenes.keySet()) state.detach(playerId, scene);
    }

    private void handleChunkSent(UUID playerId, ViewerVisibility state, UUID worldId, Set<ManagedScene> scenes) {
        if (!worldId.equals(spatial.worldIdOf(playerId))) return;
        Player player = spatial.playerOf(playerId);
        Connection conn = spatial.connectionOf(playerId);
        if (player == null || !delivery.isReady(player, conn)) return;
        double px = spatial.resolveX(playerId, player), py = spatial.resolveY(playerId, player), pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        SceneViewerState.ClaimBatch batch = collectFromBucket(scenes, playerId, state, player, conn, px, py, pz, null);
        if (batch != null) flushClaimedBatch(playerId, state, player, conn, batch);
    }

    private void handleChunkForgotten(UUID playerId, ViewerVisibility state, UUID worldId, Set<ManagedScene> scenes) {
        if (!worldId.equals(spatial.worldIdOf(playerId))) return;
        IntArrayList removeIds = null;
        for (ManagedScene scene : scenes) {
            if (!scene.viewers().contains(playerId)) continue;
            if (dispatchCrossShard(scene, playerId, state, true)) continue;
            if (state.detach(playerId, scene)) {
                if (removeIds == null) removeIds = new IntArrayList(4);
                scene.appendRemoveIds(removeIds);
            }
        }
        Player player = spatial.playerOf(playerId);
        if (removeIds != null && !removeIds.isEmpty() && player != null) {
            delivery.sendSingle(player, spatial.connectionOf(playerId), new ClientboundRemoveEntitiesPacket(removeIds));
        }
    }

    private void reconcilePlayerPosition(UUID playerId, ViewerVisibility state) {
        if (currentViewerState(playerId) != state) return;
        UUID worldId = spatial.worldIdOf(playerId);
        Player player = spatial.playerOf(playerId);
        if (worldId == null || player == null) return;
        double px = spatial.resolveX(playerId, player), py = spatial.resolveY(playerId, player), pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        Connection conn = spatial.connectionOf(playerId);
        boolean ready = delivery.isReady(player, conn);
        evictOutOfRangeScenes(playerId, state, player, conn, worldId, px, py, pz, ready);
        if (ready) scanNearbyChunks(playerId, state, player, conn, worldId, px, py, pz);
    }

    private void evictOutOfRangeScenes(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            UUID worldId, double px, double py, double pz, boolean sendPackets
    ) {
        IntArrayList removeIds = null;
        for (ManagedScene scene : state.visibleScenes.keySet()) {
            if (isRetainedScene(scene, playerId, player, worldId, px, py, pz)) continue;
            if (dispatchCrossShard(scene, playerId, state, false)) continue;
            if (state.detach(playerId, scene) && sendPackets) {
                if (removeIds == null) removeIds = new IntArrayList(4);
                scene.appendRemoveIds(removeIds);
            }
        }
        if (removeIds != null && !removeIds.isEmpty()) delivery.sendSingle(player, conn, new ClientboundRemoveEntitiesPacket(removeIds));
    }

    private boolean isRetainedScene(ManagedScene scene, UUID playerId, Player player, UUID worldId, double px, double py, double pz) {
        return scene.isAlive() && worldId.equals(scene.worldId())
                && spatial.hasSentChunk(playerId, player, worldId, scene.chunkKey())
                && scene.canRetainViewerAt(player, px, py, pz);
    }

    private void scanNearbyChunks(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            UUID worldId, double px, double py, double pz
    ) {
        ChunkBucketGrid.WorldBuckets<ManagedScene> world = grid.world(worldId);
        if (world == null || world.isEmpty()) return;
        int centerCx = ((int) Math.floor(px)) >> 4, centerCz = ((int) Math.floor(pz)) >> 4;
        int scanRadius = scanChunkRadiusFor(worldId);
        SceneViewerState.ClaimBatch batch = null;
        for (int dx = -scanRadius; dx <= scanRadius; dx++) {
            for (int dz = -scanRadius; dz <= scanRadius; dz++) {
                long chunkKey = PackedPos.packChunk(centerCx + dx, centerCz + dz);
                Set<ManagedScene> scenes = world.get(chunkKey);
                if (scenes != null && spatial.hasSentChunk(playerId, player, worldId, chunkKey)) {
                    batch = collectFromBucket(scenes, playerId, state, player, conn, px, py, pz, batch);
                }
            }
        }
        batch = collectLongRangeOutliers(worldId, playerId, state, player, conn, px, py, pz, batch);
        if (batch != null) flushClaimedBatch(playerId, state, player, conn, batch);
    }

    private SceneViewerState.@Nullable ClaimBatch collectLongRangeOutliers(
            UUID worldId, UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            double px, double py, double pz, SceneViewerState.@Nullable ClaimBatch batch
    ) {
        Set<ManagedScene> outliers = longRangeScenes.get(worldId);
        if (outliers == null || outliers.isEmpty()) return batch;
        for (ManagedScene scene : outliers) {
            if (!isClaimableOutlier(scene, worldId, playerId, player, px, py, pz)) continue;
            if (dispatchCrossShard(scene, playerId, state, false)) continue;
            if (batch == null) batch = new SceneViewerState.ClaimBatch();
            batch.claimLocal(scene, playerId, state.visibleScenes, player, conn);
        }
        return batch;
    }

    private boolean isClaimableOutlier(
            ManagedScene scene, UUID worldId, UUID playerId, Player player, double px, double py, double pz
    ) {
        return spatial.hasSentChunk(playerId, player, worldId, scene.chunkKey())
                && !scene.viewers().contains(playerId)
                && scene.canSeeAt(player, px, py, pz);
    }

    private SceneViewerState.@Nullable ClaimBatch collectFromBucket(
            Set<ManagedScene> scenes, UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            double px, double py, double pz, SceneViewerState.@Nullable ClaimBatch batch
    ) {
        for (ManagedScene scene : scenes) {
            if (scene.viewers().contains(playerId) || !scene.canSeeAt(player, px, py, pz)) continue;
            if (dispatchCrossShard(scene, playerId, state, false)) continue;
            if (batch == null) batch = new SceneViewerState.ClaimBatch();
            batch.claimLocal(scene, playerId, state.visibleScenes, player, conn);
        }
        return batch;
    }

    private boolean dispatchCrossShard(ManagedScene scene, UUID id, ViewerVisibility state, boolean forgotten) {
        ShardedEventLoop shard = scene.ownerShard();
        if (shard == null || !shard.isRunning() || shard.inEventLoop()) return false;
        synchronized (state.pending) {
            var batch = state.pending.get(shard);
            if (batch != null) {
                if (forgotten) batch.put(scene, true);
                else batch.putIfAbsent(scene, false);
                return true;
            }
            batch = new IdentityHashMap<>(4);
            batch.put(scene, forgotten);
            state.pending.put(shard, batch);
        }
        shard.execute(() -> reconcileBatch(id, state, shard));
        return true;
    }

    private void reconcileBatch(UUID id, ViewerVisibility state, ShardedEventLoop shard) {
        Map<ManagedScene, Boolean> batch;
        synchronized (state.pending) {
            batch = state.pending.remove(shard);
        }
        if (currentViewerState(id) != state) return;
        Player player = spatial.playerOf(id);
        UUID world = spatial.worldIdOf(id);
        if (player == null || world == null) return;
        double x = spatial.resolveX(id, player), y = spatial.resolveY(id, player), z = spatial.resolveZ(id, player);
        Connection conn = spatial.connectionOf(id);
        boolean ready = delivery.isReady(player, conn);
        IntArrayList removed = null;
        for (var scene : batch.keySet()) {
            if (!scene.viewers().contains(id)) continue;
            if (!batch.get(scene) && isRetainedScene(scene, id, player, world, x, y, z)) continue;
            if (state.detach(id, scene) && ready) {
                if (removed == null) removed = new IntArrayList(4);
                scene.appendRemoveIds(removed);
            }
        }
        finishBatch(id, state, batch, player, conn, removed);
    }

    private void finishBatch(UUID id, ViewerVisibility state, Map<ManagedScene, Boolean> batch,
                             Player player, @Nullable Connection conn, @Nullable IntArrayList removed) {
        if (currentViewerState(id) != state) return;
        if (removed != null) delivery.sendSingle(player, conn, new ClientboundRemoveEntitiesPacket(removed));
        for (var scene : batch.keySet()) claimOnOwnerShard(scene, id, state);
    }

    private void claimOnOwnerShard(ManagedScene scene, UUID playerId, ViewerVisibility state) {
        if (!scene.isAlive() || scene.viewers().contains(playerId)) return;
        Player player = spatial.playerOf(playerId);
        Connection conn = spatial.connectionOf(playerId);
        if (!isClaimableOnOwnerShard(scene, playerId, player, conn)) return;
        var added = scene.tryAddViewer(playerId, player, conn, true);
        if (added == null) return;
        state.visibleScenes.put(scene, added);
        if (currentViewerState(playerId) != state || !spatial.isTracked(playerId)) {
            scene.viewers().remove(playerId, added);
            state.visibleScenes.remove(scene, added);
            return;
        }
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(scene.nodeCount() * 3);
        scene.appendSpawnPackets(batch);
        if (!batch.isEmpty()) delivery.sendBundle(player, conn, batch);
    }

    private boolean isClaimableOnOwnerShard(
            ManagedScene scene, UUID playerId, @Nullable Player player, @Nullable Connection conn
    ) {
        if (player == null || !scene.worldId().equals(spatial.worldIdOf(playerId)) || !delivery.isReady(player, conn)) return false;
        if (!spatial.hasSentChunk(playerId, player, scene.worldId(), scene.chunkKey())) return false;
        double px = spatial.resolveX(playerId, player), py = spatial.resolveY(playerId, player), pz = spatial.resolveZ(playerId, player);
        return !Double.isNaN(px) && !Double.isNaN(pz) && scene.canSeeAt(player, px, py, pz);
    }

    private void flushClaimedBatch(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn, SceneViewerState.ClaimBatch batch
    ) {
        if (!batch.spawnBatch.isEmpty()) delivery.sendBundle(player, conn, batch.spawnBatch);
        if (batch.unpinned != null && !batch.unpinned.isEmpty()) {
            var resync = SceneViewerState.finalizeUnpinnedSpawns(playerId, state.visibleScenes, batch.unpinned);
            if (resync != null && !resync.isEmpty()) delivery.sendBundle(player, conn, resync);
        }
    }

    private @Nullable ViewerVisibility currentViewerState(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(viewerKey) : null;
    }

    private void removeViewerState(UUID playerId, ViewerVisibility expected) {
        AetherSession session = sessions.find(playerId);
        if (session != null) {
            session.update(viewerKey, cur -> cur == expected ? null : cur);
        }
    }

    private ViewerVisibility viewerState(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        if (session == null) {
            session = sessions.attachSynthetic(playerId, spatial.worldIdOf(playerId));
        }
        ViewerVisibility state = session.getOrCreate(viewerKey);
        state.ownerId = playerId;
        return state;
    }

    private int scanChunkRadiusFor(UUID worldId) {
        SceneRadiusHistogram h = worldRadii.get(worldId);
        return h != null ? h.maxRadius() : SceneRadiusHistogram.DEFAULT_SCAN_CHUNK_RADIUS;
    }

    private static final class ViewerVisibility {
        volatile @Nullable UUID ownerId;
        final Map<ManagedScene, ManagedScene.ViewerEntry> visibleScenes = new ConcurrentHashMap<>();
        final Map<ShardedEventLoop, Map<ManagedScene, Boolean>> pending = new IdentityHashMap<>(2);
        final AtomicBoolean reconcilePending = new AtomicBoolean(false);

        boolean detach(UUID id, ManagedScene scene) {
            var expected = visibleScenes.remove(scene);
            return expected != null && scene.viewers().remove(id, expected);
        }
    }
}

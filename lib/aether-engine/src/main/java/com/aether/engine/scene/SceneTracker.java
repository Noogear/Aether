package com.aether.engine.scene;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.ChunkBucketGrid;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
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

    private static final int DEFAULT_SCAN_CHUNK_RADIUS = 3;
    private static final int MAX_SCAN_CHUNK_RADIUS = 10;

    private final SceneDelivery delivery;
    private final SpatialTrackAccess spatial;
    private final ShardedEventLoopGroup loops;
    private final ChunkBucketGrid<ManagedScene> grid = new ChunkBucketGrid<>();
    private final Map<UUID, RadiusHistogram> worldRadii = new ConcurrentHashMap<>();
    private final Map<UUID, ViewerVisibility> viewerStates = new ConcurrentHashMap<>();

    SceneTracker(SceneDelivery delivery, SpatialTrackAccess spatial) {
        this.delivery = delivery;
        this.spatial = spatial;
        this.loops = spatial.eventLoops();
    }

    void addScene(ManagedScene scene) {
        worldRadii.computeIfAbsent(scene.worldId(), ignored -> new RadiusHistogram()).increment(chunkRadiusOf(scene.viewers().viewRadiusBlocks()));
        grid.add(scene.worldId(), scene.chunkKey(), scene);
    }

    void removeScene(ManagedScene scene) {
        grid.remove(scene.worldId(), scene.chunkKey(), scene);
        RadiusHistogram hist = worldRadii.get(scene.worldId());
        if (hist != null) hist.decrement(chunkRadiusOf(scene.viewers().viewRadiusBlocks()));
    }

    void relocateScene(ManagedScene scene, long prevChunk, long nextChunk) {
        grid.relocate(scene.worldId(), prevChunk, nextChunk, scene);
    }

    void removeWorld(UUID worldId) {
        grid.removeWorld(worldId);
        worldRadii.remove(worldId);
    }

    void recordVisibleScene(UUID playerId, ManagedScene scene) {
        if (!spatial.isTracked(playerId)) return;
        ViewerVisibility state = viewerState(playerId);
        state.visibleScenes.add(scene);
        if (!spatial.isTracked(playerId)) { state.visibleScenes.remove(scene); viewerStates.remove(playerId, state); }
    }

    void unrecordVisibleScene(UUID playerId, ManagedScene scene) {
        ViewerVisibility state = viewerStates.get(playerId);
        if (state != null) state.visibleScenes.remove(scene);
    }

    void clear() {
        for (ViewerVisibility state : viewerStates.values()) state.visibleScenes.clear();
        viewerStates.clear();
        grid.clear();
        worldRadii.clear();
    }

    @Override public void onPlayerWorldReset(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid) {
        ViewerVisibility state = viewerStates.get(playerId);
        if (state != null) loops.executeFor(playerId, () -> detachAllVisible(playerId, state));
    }
    @Override public void onPlayerChunkSent(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid, int cx, int cz) {
        long key = PackedPos.packChunk(cx, cz);
        loops.executeFor(playerId, () -> handleChunkSent(playerId, wid, key));
    }
    @Override public void onPlayerChunkForgotten(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid, int cx, int cz) {
        long key = PackedPos.packChunk(cx, cz);
        loops.executeFor(playerId, () -> handleChunkForgotten(playerId, wid, key));
    }
    @Override public void onPlayerPosition(UUID playerId, @Nullable Player p, @Nullable Connection c, UUID wid, double x, double y, double z) {
        ViewerVisibility state = viewerState(playerId);
        if (state.reconcilePending.compareAndSet(false, true)) {
            loops.executeFor(playerId, () -> {
                state.reconcilePending.set(false);
                reconcilePlayerPosition(playerId, state);
            });
        }
    }
    @Override public void onPlayerDisconnected(UUID playerId) {
        ViewerVisibility removed = viewerStates.remove(playerId);
        if (removed != null) loops.executeFor(playerId, () -> detachAllVisible(playerId, removed));
    }

    private void detachAllVisible(UUID playerId, ViewerVisibility state) {
        for (ManagedScene scene : state.visibleScenes) { state.visibleScenes.remove(scene); scene.viewers().remove(playerId); }
    }

    private void handleChunkSent(UUID playerId, UUID worldId, long chunkKey) {
        Set<ManagedScene> scenes = grid.bucketSet(worldId, chunkKey);
        if (scenes == null) return;
        Player player = spatial.playerOf(playerId);
        Connection conn = spatial.connectionOf(playerId);
        if (player == null || !delivery.isReady(player, conn)) return;
        double px = spatial.resolveX(playerId, player), pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        ViewerVisibility state = viewerState(playerId);
        SceneViewerState.ClaimBatch batch = collectFromBucket(scenes, playerId, state, player, conn, px, pz, null);
        if (batch != null) flushClaimedBatch(playerId, state, player, conn, batch);
    }

    private void handleChunkForgotten(UUID playerId, UUID worldId, long chunkKey) {
        Set<ManagedScene> scenes = grid.bucketSet(worldId, chunkKey);
        if (scenes == null) return;
        ViewerVisibility state = viewerStates.get(playerId);
        IntArrayList removeIds = null;
        for (ManagedScene scene : scenes) {
            if (dispatchCrossShardEvict(scene, playerId, state, true)) continue;
            if (scene.viewers().remove(playerId)) {
                if (state != null) state.visibleScenes.remove(scene);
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
        UUID worldId = spatial.worldIdOf(playerId);
        Player player = spatial.playerOf(playerId);
        if (worldId == null || player == null) return;
        double px = spatial.resolveX(playerId, player), pz = spatial.resolveZ(playerId, player);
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
        for (ManagedScene scene : state.visibleScenes) {
            if (isRetainedScene(scene, playerId, player, worldId, px, pz)) continue;
            if (dispatchCrossShardEvict(scene, playerId, state, sendPackets)) continue;
            state.visibleScenes.remove(scene);
            if (scene.viewers().remove(playerId) && sendPackets) {
                if (removeIds == null) removeIds = new IntArrayList(4);
                scene.appendRemoveIds(removeIds);
            }
        }
        if (removeIds != null && !removeIds.isEmpty()) delivery.sendSingle(player, conn, new ClientboundRemoveEntitiesPacket(removeIds));
    }

    private boolean isRetainedScene(ManagedScene scene, UUID playerId, Player player, UUID worldId, double px, double pz) {
        return scene.isAlive() && worldId.equals(scene.worldId())
                && spatial.hasSentChunk(playerId, player, worldId, scene.chunkKey())
                && scene.canRetainViewerAt(player, px, pz);
    }

    private boolean dispatchCrossShardEvict(ManagedScene scene, UUID playerId, @Nullable ViewerVisibility state, boolean sendPacket) {
        ShardedEventLoop ownerShard = scene.ownerShard();
        if (ownerShard == null || !ownerShard.isRunning() || ownerShard.inEventLoop()) return false;
        ownerShard.execute(() -> evictOnOwnerShard(scene, playerId, state, sendPacket));
        return true;
    }

    private void scanNearbyChunks(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            UUID worldId, double px, double pz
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
                    batch = collectFromBucket(scenes, playerId, state, player, conn, px, pz, batch);
                }
            }
        }
        if (batch != null) flushClaimedBatch(playerId, state, player, conn, batch);
    }

    private SceneViewerState.@Nullable ClaimBatch collectFromBucket(
            Set<ManagedScene> scenes, UUID playerId, ViewerVisibility state, Player player, @Nullable Connection conn,
            double px, double pz, SceneViewerState.@Nullable ClaimBatch batch
    ) {
        for (ManagedScene scene : scenes) {
            if (scene.viewers().contains(playerId) || !scene.canSeeAt(player, px, pz)) continue;
            if (dispatchCrossShardClaim(scene, playerId, state)) continue;
            if (batch == null) batch = new SceneViewerState.ClaimBatch();
            batch.claimLocal(scene, playerId, state.visibleScenes, player, conn);
        }
        return batch;
    }

    private boolean dispatchCrossShardClaim(ManagedScene scene, UUID playerId, ViewerVisibility state) {
        ShardedEventLoop ownerShard = scene.ownerShard();
        if (ownerShard == null || !ownerShard.isRunning() || ownerShard.inEventLoop()) return false;
        ownerShard.execute(() -> claimOnOwnerShard(scene, playerId, state));
        return true;
    }

    private void claimOnOwnerShard(ManagedScene scene, UUID playerId, ViewerVisibility state) {
        if (!scene.isAlive() || scene.viewers().contains(playerId)) return;
        Player player = spatial.playerOf(playerId);
        Connection conn = spatial.connectionOf(playerId);
        if (!isClaimableOnOwnerShard(scene, playerId, player, conn)) return;
        if (scene.tryAddViewer(playerId, player, conn, true) == null) return;
        state.visibleScenes.add(scene);
        if (!spatial.isTracked(playerId)) {
            scene.viewers().remove(playerId);
            state.visibleScenes.remove(scene);
            return;
        }
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(scene.nodeCount() * 3);
        scene.appendSpawnPackets(batch);
        if (!batch.isEmpty()) delivery.sendBundle(player, conn, batch);
    }

    private boolean isClaimableOnOwnerShard(
            ManagedScene scene, UUID playerId, @Nullable Player player, @Nullable Connection conn
    ) {
        if (player == null || !delivery.isReady(player, conn)) return false;
        if (!spatial.hasSentChunk(playerId, player, scene.worldId(), scene.chunkKey())) return false;
        double px = spatial.resolveX(playerId, player), pz = spatial.resolveZ(playerId, player);
        return !Double.isNaN(px) && !Double.isNaN(pz) && scene.canSeeAt(player, px, pz);
    }

    private void evictOnOwnerShard(ManagedScene scene, UUID playerId, @Nullable ViewerVisibility state, boolean sendPacket) {
        if (state != null) state.visibleScenes.remove(scene);
        if (!scene.viewers().remove(playerId) || !sendPacket) return;
        Player player = spatial.playerOf(playerId);
        if (player != null) delivery.sendSingle(player, spatial.connectionOf(playerId), new ClientboundRemoveEntitiesPacket(scene.rawEntityIds()));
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

    private ViewerVisibility viewerState(UUID playerId) { return viewerStates.computeIfAbsent(playerId, ignored -> new ViewerVisibility()); }
    private static int chunkRadiusOf(double r) { return Math.min(MAX_SCAN_CHUNK_RADIUS, Math.max(DEFAULT_SCAN_CHUNK_RADIUS, ((int) Math.ceil(r / 16.0D)) + 1)); }
    private int scanChunkRadiusFor(UUID worldId) {
        RadiusHistogram h = worldRadii.get(worldId);
        return h != null ? h.maxRadius : DEFAULT_SCAN_CHUNK_RADIUS;
    }

    private static final class RadiusHistogram {
        private final int[] counts = new int[MAX_SCAN_CHUNK_RADIUS + 1];
        volatile int maxRadius = DEFAULT_SCAN_CHUNK_RADIUS;
        synchronized void increment(int r) { counts[r]++; if (r > maxRadius) maxRadius = r; }
        synchronized void decrement(int r) {
            if (counts[r] > 0) counts[r]--;
            if (r == maxRadius && counts[r] == 0) {
                int next = DEFAULT_SCAN_CHUNK_RADIUS;
                for (int i = MAX_SCAN_CHUNK_RADIUS; i > DEFAULT_SCAN_CHUNK_RADIUS; i--) { if (counts[i] > 0) { next = i; break; } }
                maxRadius = next;
            }
        }
    }

    private static final class ViewerVisibility {
        final Set<ManagedScene> visibleScenes = ConcurrentHashMap.newKeySet();
        final AtomicBoolean reconcilePending = new AtomicBoolean(false);
    }
}

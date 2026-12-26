package com.aether.engine.scene;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.scene.SceneViewerState.ClaimBatch;
import com.aether.engine.scene.SceneViewerState.ViewerEntry;
import com.aether.engine.scene.SceneViewerState.ViewerVisibility;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import io.netty.util.concurrent.FastThreadLocal;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.UUID;

/**
 * Lock-free Folia-safe spatial observer and viewer reconciler backed by {@link SpatialTrackAccess},
 * {@link SceneSpatialIndex}, and {@link SceneQuotaTracker}.
 */
@HotPath
@ThreadSafe
final class SceneTracker implements SpatialTrackAccess.SpatialObserver {

    private static final int MAX_SWAPS_PER_SCAN = 2;

    private final class RingScanScratch implements SceneSpatialIndex.BucketVisitor<ManagedScene> {
        @Nullable UUID playerId;
        @Nullable ViewerVisibility state;
        @Nullable Player player;
        @Nullable Object readyConn;
        @Nullable UUID worldId;
        double px;
        double pz;
        int swapsLeft;
        @Nullable ClaimBatch batch;
        boolean inUse;

        boolean tryAcquire(UUID pid, ViewerVisibility st, Player p, Object conn, UUID wid, double x, double z) {
            if (inUse) return false;
            inUse = true;
            this.playerId = pid;
            this.state = st;
            this.player = p;
            this.readyConn = conn;
            this.worldId = wid;
            this.px = x;
            this.pz = z;
            this.swapsLeft = MAX_SWAPS_PER_SCAN;
            this.batch = null;
            return true;
        }

        @Override
        public boolean visit(long chunkKey, Set<ManagedScene> scenes) {
            UUID pid = this.playerId;
            ViewerVisibility st = this.state;
            Player p = this.player;
            Object conn = this.readyConn;
            UUID wid = this.worldId;
            if (pid == null || st == null || p == null || conn == null || wid == null) return false;
            if (currentViewerState(pid) != st) return false;
            if (spatial.hasSentChunk(pid, p, wid, chunkKey)) collectFromBucket(scenes, this);
            return true;
        }

        void release() {
            playerId = null;
            state = null;
            player = null;
            readyConn = null;
            worldId = null;
            batch = null;
            inUse = false;
        }
    }

    private final SceneDelivery delivery;
    private final SpatialTrackAccess spatial;
    private final SessionRegistry sessions;
    private final SessionKey<ViewerVisibility> viewerKey;
    private final ShardedEventLoopGroup loops;
    private final SceneQuotaTracker quotas;
    private final SceneSpatialIndex<ManagedScene> index = new SceneSpatialIndex<>();
    private final FastThreadLocal<RingScanScratch> scanScratch = new FastThreadLocal<>() {
        @Override
        protected RingScanScratch initialValue() {
            return new RingScanScratch();
        }
    };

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
        this.quotas = new SceneQuotaTracker(delivery, spatial, sessions, viewerKey);
    }

    SceneQuotaTracker quotas() { return quotas; }
    void addScene(ManagedScene scene) {
        index.add(scene.worldId(), scene.chunkKey(), scene.viewers().viewRadiusBlocks(), scene);
    }
    void removeScene(ManagedScene scene) {
        index.remove(scene.worldId(), scene.chunkKey(), scene.viewers().viewRadiusBlocks(), scene);
    }
    void relocateScene(ManagedScene scene, long prevChunk, long nextChunk) { index.relocate(scene.worldId(), scene, prevChunk, nextChunk); }
    void removeWorld(UUID worldId) { index.removeWorld(worldId); }

    @Nullable ViewerEntry tryClaimSceneViewer(
            ManagedScene scene, UUID id, Player player, Object readyConn, double px, double pz
    ) {
        ViewerVisibility state = viewerState(id);
        if (state == null) return null;
        ViewerEntry claimed = quotas.claimViewer(
                scene, id, state, player, readyConn, px, pz,
                () -> currentViewerState(id) == state && spatial.playerOf(id) == player
        );
        if (claimed == null && !spatial.isTracked(id)) removeViewerState(id, state);
        return claimed;
    }

    void unrecordVisibleScene(ViewerEntry entry, ManagedScene scene) {
        ViewerVisibility state = currentViewerState(entry.playerId());
        if (state != null) state.unrecordVisible(scene, entry);
    }

    void refreshAllViewers() {
        for (AetherSession session : sessions.onlineSnapshot()) {
            refreshViewer(session.playerId());
        }
    }

    void clear() {
        for (AetherSession session : sessions.onlineSnapshot()) {
            ViewerVisibility state = session.remove(viewerKey);
            if (state != null) state.clearAll();
        }
        sessions.keys().unregister(viewerKey);
        index.clear();
    }

    @Override
    public void onChunkSent(UUID playerId, UUID wid, int cx, int cz) {
        Set<ManagedScene> scenes = index.bucketSet(wid, PackedPos.packChunk(cx, cz));
        if (scenes == null || scenes.isEmpty()) return;
        ViewerVisibility state = viewerState(playerId);
        if (state != null) loops.executeFor(playerId, () -> {
            if (currentViewerState(playerId) == state) handleChunkSent(playerId, state, wid, scenes);
        });
    }

    @Override
    public void onChunkForgotten(UUID playerId, UUID wid, int cx, int cz) {
        Set<ManagedScene> scenes = index.bucketSet(wid, PackedPos.packChunk(cx, cz));
        if (scenes == null || scenes.isEmpty()) return;
        ViewerVisibility state = currentViewerState(playerId);
        if (state != null) loops.executeFor(playerId, () -> {
            if (currentViewerState(playerId) == state) handleChunkForgotten(playerId, state, wid, scenes);
        });
    }

    @Override public void onPositionChanged(UUID playerId, UUID wid, double x, double y, double z) { refreshViewer(playerId); }

    void refreshViewer(UUID playerId) {
        ViewerVisibility state = viewerState(playerId);
        if (state != null && state.reconcilePending.compareAndSet(false, true)) {
            loops.executeFor(playerId, () -> {
                state.reconcilePending.set(false);
                reconcilePlayerPosition(playerId, state);
            });
        }
    }

    @Override
    public void onWorldReset(UUID playerId, UUID worldId) {
        AetherSession session = sessions.find(playerId);
        ViewerVisibility removed = session != null ? session.remove(viewerKey) : null;
        if (removed != null) detachVisibilityState(removed);
    }

    private void detachVisibilityState(ViewerVisibility state) {
        UUID ownerId = state.ownerId;
        if (ownerId != null && !state.visibleScenes.isEmpty()) {
            loops.executeFor(ownerId, () -> {
                for (ManagedScene scene : state.visibleScenes.keySet()) state.detach(ownerId, scene);
            });
        }
    }

    private void handleChunkSent(UUID playerId, ViewerVisibility state, UUID worldId, Set<ManagedScene> scenes) {
        if (!worldId.equals(spatial.worldIdOf(playerId))) return;
        Player player = spatial.playerOf(playerId);
        if (player == null) return;
        Object readyConn = delivery.resolveReady(player, spatial.connectionOf(playerId));
        if (readyConn == null) return;
        double px = spatial.resolveX(playerId, player), pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        RingScanScratch borrowed = scanScratch.get();
        boolean pooled = borrowed.tryAcquire(playerId, state, player, readyConn, worldId, px, pz);
        RingScanScratch scan = pooled ? borrowed : createScan(playerId, state, player, readyConn, worldId, px, pz);
        try {
            collectFromBucket(scenes, scan);
            if (scan.batch != null) flushClaimedBatch(playerId, state, player, readyConn, scan.batch);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    private void handleChunkForgotten(UUID playerId, ViewerVisibility state, UUID worldId, Set<ManagedScene> scenes) {
        if (!worldId.equals(spatial.worldIdOf(playerId))) return;
        IntArrayList removeIds = null;
        for (ManagedScene scene : scenes) {
            if (!scene.viewers().contains(playerId) || quotas.dispatchCrossShard(scene, playerId, state, true)) continue;
            if (state.detach(playerId, scene)) {
                if (removeIds == null) removeIds = new IntArrayList(4);
                scene.appendRemoveIds(removeIds);
            }
        }
        Player player = spatial.playerOf(playerId);
        if (removeIds != null && !removeIds.isEmpty() && player != null) {
            Object readyConn = delivery.resolveReady(player, spatial.connectionOf(playerId));
            if (readyConn != null) delivery.sendSingle(player, readyConn, new ClientboundRemoveEntitiesPacket(removeIds));
        }
    }

    private void reconcilePlayerPosition(UUID playerId, ViewerVisibility state) {
        if (currentViewerState(playerId) != state) return;
        UUID worldId = spatial.worldIdOf(playerId);
        Player player = spatial.playerOf(playerId);
        if (worldId == null || player == null) return;
        double px = spatial.resolveX(playerId, player), pz = spatial.resolveZ(playerId, player);
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        Object readyConn = delivery.resolveReady(player, spatial.connectionOf(playerId));
        evictOutOfRangeAndOverCap(playerId, state, player, readyConn, worldId, px, pz);
        if (readyConn != null) scanNearbyChunks(playerId, state, player, readyConn, worldId, px, pz);
    }

    private void evictOutOfRangeAndOverCap(
            UUID playerId, ViewerVisibility state, Player player, @Nullable Object readyConn,
            UUID worldId, double px, double pz
    ) {
        IntArrayList removeIds = null;
        for (ManagedScene scene : state.visibleScenes.keySet()) {
            if (quotas.isRetainedScene(scene, playerId, player, worldId, px, pz)) continue;
            removeIds = detachOrDispatchEviction(scene, playerId, state, readyConn, false, removeIds);
        }
        for (ManagedScene excess : quotas.findOverCapEvictions(playerId, state, px, pz)) {
            removeIds = detachOrDispatchEviction(excess, playerId, state, readyConn, true, removeIds);
        }
        if (removeIds != null && !removeIds.isEmpty() && readyConn != null) {
            delivery.sendSingle(player, readyConn, new ClientboundRemoveEntitiesPacket(removeIds));
        }
    }

    private @Nullable IntArrayList detachOrDispatchEviction(
            ManagedScene scene, UUID playerId, ViewerVisibility state, @Nullable Object readyConn,
            boolean forceEvict, @Nullable IntArrayList removeIds
    ) {
        if (quotas.dispatchCrossShard(scene, playerId, state, forceEvict)) return removeIds;
        if (state.detach(playerId, scene) && readyConn != null) {
            IntArrayList ids = removeIds != null ? removeIds : new IntArrayList(4);
            scene.appendRemoveIds(ids);
            return ids;
        }
        return removeIds;
    }

    private void scanNearbyChunks(
            UUID playerId, ViewerVisibility state, Player player, Object readyConn,
            UUID worldId, double px, double pz
    ) {
        RingScanScratch borrowed = scanScratch.get();
        boolean pooled = borrowed.tryAcquire(playerId, state, player, readyConn, worldId, px, pz);
        RingScanScratch scan = pooled ? borrowed : createScan(playerId, state, player, readyConn, worldId, px, pz);
        try {
            int centerCx = ((int) Math.floor(px)) >> 4;
            int centerCz = ((int) Math.floor(pz)) >> 4;
            index.forEachRingBucket(worldId, centerCx, centerCz, scan);
            collectLongRangeOutliers(scan);
            if (scan.batch != null) flushClaimedBatch(playerId, state, player, readyConn, scan.batch);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    private void collectLongRangeOutliers(RingScanScratch scan) {
        UUID wid = scan.worldId, pid = scan.playerId;
        Player p = scan.player;
        if (wid == null || pid == null || p == null) return;
        Set<ManagedScene> outliers = index.longRangeOf(wid);
        if (outliers == null || outliers.isEmpty()) return;
        for (ManagedScene scene : outliers) {
            if (!spatial.hasSentChunk(pid, p, wid, scene.chunkKey())
                    || scene.viewers().contains(pid) || !scene.canSeeAt(p, scan.px, scan.pz)) continue;
            claimOrDispatch(scene, scan);
        }
    }

    private void collectFromBucket(Set<ManagedScene> scenes, RingScanScratch scan) {
        UUID pid = scan.playerId;
        Player p = scan.player;
        if (pid == null || p == null) return;
        for (ManagedScene scene : scenes) {
            if (scene.viewers().contains(pid) || !scene.canSeeAt(p, scan.px, scan.pz)) continue;
            claimOrDispatch(scene, scan);
        }
    }

    private void claimOrDispatch(ManagedScene scene, RingScanScratch scan) {
        UUID playerId = scan.playerId;
        ViewerVisibility state = scan.state;
        Player player = scan.player;
        Object readyConn = scan.readyConn;
        if (playerId == null || state == null || player == null || readyConn == null) return;
        ShardedEventLoop shard = scene.ownerShard();
        boolean running = shard != null && shard.isRunning();
        if (running && !shard.inEventLoop()) {
            if (quotas.claimCrossShard(scene, shard, playerId, state, player, readyConn, scan.px, scan.pz, scan.swapsLeft > 0)) {
                scan.swapsLeft--;
            }
            return;
        }
        claimLocalWithSwap(scene, scan, playerId, state, player, readyConn, running);
    }

    private void claimLocalWithSwap(
            ManagedScene scene, RingScanScratch scan, UUID playerId, ViewerVisibility state,
            Player player, Object readyConn, boolean running
    ) {
        if (scan.batch == null) scan.batch = new ClaimBatch();
        if (scan.batch.claimLocal(scene, playerId, state, quotas, player, readyConn, scan.px, scan.pz, running)) return;
        if (scan.swapsLeft <= 0) return;
        String group = quotas.resolveCountedGroup(scene, playerId);
        if (group == null) return;
        var outcome = quotas.trySwapFartherVictim(scene, group, playerId, state, player, readyConn, scan.px, scan.pz);
        if (outcome != SceneQuotaTracker.SwapOutcome.NONE) scan.swapsLeft--;
        if (outcome == SceneQuotaTracker.SwapOutcome.EVICTED_LOCAL) {
            scan.batch.claimLocal(scene, playerId, state, quotas, player, readyConn, scan.px, scan.pz, running);
        }
    }

    private void flushClaimedBatch(
            UUID playerId, ViewerVisibility state, Player player, Object readyConn, ClaimBatch batch
    ) {
        if (!batch.spawnBatch.isEmpty()) delivery.sendBundle(player, readyConn, batch.spawnBatch);
        if (batch.unpinned != null) {
            var resync = SceneViewerState.finalizeUnpinnedSpawns(playerId, state, batch.unpinned);
            if (resync != null && !resync.isEmpty()) delivery.sendBundle(player, readyConn, resync);
        }
    }

    private RingScanScratch createScan(
            UUID pid, ViewerVisibility st, Player p, Object conn, UUID wid, double x, double z
    ) {
        RingScanScratch fallback = new RingScanScratch();
        fallback.tryAcquire(pid, st, p, conn, wid, x, z);
        return fallback;
    }

    private @Nullable ViewerVisibility currentViewerState(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(viewerKey) : null;
    }

    private void removeViewerState(UUID playerId, ViewerVisibility expected) {
        AetherSession session = sessions.find(playerId);
        if (session != null) session.update(viewerKey, cur -> cur == expected ? null : cur);
    }

    private @Nullable ViewerVisibility viewerState(UUID playerId) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return null;
        ViewerVisibility state = session.getOrCreate(viewerKey);
        state.ownerId = playerId;
        return state;
    }
}

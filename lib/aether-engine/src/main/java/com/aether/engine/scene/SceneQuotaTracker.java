package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.scene.SceneViewerState.Reconcile;
import com.aether.engine.scene.SceneViewerState.ViewerEntry;
import com.aether.engine.scene.SceneViewerState.ViewerVisibility;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Package-private budget group registry, per-viewer quota enforcer, and cross-shard
 * claim/eviction coordinator for {@link SceneTracker}. Maintains linearizable membership/count
 * updates inside {@link ViewerVisibility} with policy-version resync and nearest-scene swapping.
 */
@ThreadSafe
final class SceneQuotaTracker {

    private static final double SWAP_HYSTERESIS_BLOCKS = 6.0D;

    private record ScoredScene(ManagedScene scene, double distSq) {}

    private final SceneDelivery delivery;
    private final SpatialTrackAccess spatial;
    private final SessionRegistry sessions;
    private final SessionKey<ViewerVisibility> viewerKey;
    private final ConcurrentHashMap<String, SceneBudgetPolicy> policies = new ConcurrentHashMap<>();
    private final AtomicLong policyVersion = new AtomicLong();

    SceneQuotaTracker(
            SceneDelivery delivery,
            SpatialTrackAccess spatial,
            SessionRegistry sessions,
            SessionKey<ViewerVisibility> viewerKey
    ) {
        this.delivery = delivery;
        this.spatial = spatial;
        this.sessions = sessions;
        this.viewerKey = viewerKey;
    }

    void setPolicy(String budgetGroup, SceneBudgetPolicy policy) {
        requireGroup(budgetGroup);
        policies.put(budgetGroup, Objects.requireNonNull(policy, "policy"));
        policyVersion.incrementAndGet();
    }

    void clearPolicy(String budgetGroup) {
        requireGroup(budgetGroup);
        if (policies.remove(budgetGroup) != null) {
            policyVersion.incrementAndGet();
        }
    }

    @Nullable SceneBudgetPolicy policyOf(@Nullable String budgetGroup) {
        return budgetGroup != null ? policies.get(budgetGroup) : null;
    }

    int capOf(@Nullable String budgetGroup) {
        SceneBudgetPolicy policy = policyOf(budgetGroup);
        return policy != null ? policy.maxVisiblePerViewer() : -1;
    }

    /** Rebuilds per-viewer quota counts lazily when policies changed since the viewer's last check. */
    void syncViewerIfStale(UUID playerId, ViewerVisibility state) {
        long version = policyVersion.get();
        if (state.syncedPolicyVersion != version) {
            state.resyncQuotas(playerId, this, version);
        }
    }

    /** Resolves the quota group that {@code viewerId} must pay for {@code scene}, or {@code null} if exempt. */
    @Nullable String resolveCountedGroup(ManagedScene scene, UUID viewerId) {
        String group = scene.budgetGroup();
        if (group == null) return null;
        SceneBudgetPolicy policy = policies.get(group);
        if (policy == null) return null;
        if (policy.exemptOwner() && viewerId.equals(scene.ownerId())) return null;
        return group;
    }

    /** Atomically verifies quota, attaches {@code player} to {@code scene}, records visibility, and classifies LOD. */
    @Nullable ViewerEntry claimViewer(
            ManagedScene scene, UUID playerId, ViewerVisibility state,
            Player player, Object readyConn, double px, double pz,
            BooleanSupplier sessionStillValid
    ) {
        syncViewerIfStale(playerId, state);
        String group = resolveCountedGroup(scene, playerId);
        int cap = capOf(group);
        if (group != null && cap >= 0 && state.quotaCount(group) >= cap) return null;
        ViewerEntry entry = scene.tryAddViewer(playerId, player, readyConn, true);
        if (entry == null) return null;
        if (!state.recordVisibleWithQuota(scene, entry, cap >= 0 ? group : null, cap)) {
            scene.viewers().remove(playerId, entry);
            return null;
        }
        if (!sessionStillValid.getAsBoolean()) {
            state.unrecordVisible(scene, entry);
            scene.viewers().remove(playerId, entry);
            return null;
        }
        scene.classifyNewViewer(entry, px, pz);
        return entry;
    }

    /** Finds excess farthest scenes for any group whose active viewer count now exceeds its policy cap. */
    List<ManagedScene> findOverCapEvictions(UUID playerId, ViewerVisibility state, double px, double pz) {
        syncViewerIfStale(playerId, state);
        if (policies.isEmpty() || !state.hasCountedGroups()) return List.of();
        List<ManagedScene> evictions = null;
        for (Map.Entry<String, SceneBudgetPolicy> entry : policies.entrySet()) {
            String group = entry.getKey();
            int cap = entry.getValue().maxVisiblePerViewer();
            int count = state.quotaCount(group);
            if (count <= cap) continue;
            evictions = collectExcessFarthest(state, group, count - cap, px, pz, evictions);
        }
        return evictions != null ? evictions : List.of();
    }

    /** Dispatches a cross-shard claim or eviction task onto {@code scene}'s owning shard. */
    boolean dispatchCrossShard(ManagedScene scene, UUID id, ViewerVisibility state, Reconcile request) {
        ShardedEventLoop shard = scene.ownerShard();
        if (shard == null || shard.inEventLoop()) return false;
        enqueue(shard, scene, request, id, state);
        return true;
    }

    /** Enqueues a remote-shard candidate claim, swapping out a strictly farther visible scene when at cap. */
    boolean claimCrossShard(
            ManagedScene scene, ShardedEventLoop shard, UUID playerId, ViewerVisibility state,
            Player player, Object readyConn, double px, double pz, boolean canSwap
    ) {
        syncViewerIfStale(playerId, state);
        String group = resolveCountedGroup(scene, playerId);
        int cap = capOf(group);
        boolean swapped = false;
        if (group != null && cap >= 0 && state.quotaCount(group) >= cap) {
            if (!canSwap) return false;
            SwapOutcome outcome = trySwapFartherVictim(scene, group, playerId, state, player, readyConn, px, pz);
            if (outcome != SwapOutcome.EVICTED_LOCAL) return outcome == SwapOutcome.SCHEDULED_REMOTE;
            swapped = true;
        }
        enqueue(shard, scene, Reconcile.CHECK, playerId, state);
        return swapped;
    }

    enum SwapOutcome { NONE, EVICTED_LOCAL, SCHEDULED_REMOTE }

    /** Attempts to evict a strictly farther visible scene in {@code group}, chaining candidate claim on remote shards. */
    SwapOutcome trySwapFartherVictim(
            ManagedScene candidate, String group, UUID playerId, ViewerVisibility state,
            Player player, Object readyConn, double px, double pz
    ) {
        ManagedScene victim = findFartherSwapVictim(state, candidate, group, px, pz);
        if (victim == null) return SwapOutcome.NONE;
        ShardedEventLoop victimShard = victim.ownerShard();
        if (victimShard != null && !victimShard.inEventLoop()) {
            scheduleCrossShardSwap(victim, victimShard, candidate, playerId, state);
            return SwapOutcome.SCHEDULED_REMOTE;
        }
        if (state.detach(playerId, victim)) {
            delivery.sendSingle(player, readyConn, new ClientboundRemoveEntitiesPacket(victim.rawEntityIds()));
            return SwapOutcome.EVICTED_LOCAL;
        }
        return SwapOutcome.NONE;
    }

    boolean isRetainedScene(ManagedScene scene, UUID playerId, Player player, UUID worldId, double px, double pz) {
        return scene.isAlive() && worldId.equals(scene.worldId())
                && spatial.hasSentChunk(playerId, player, worldId, scene.chunkKey())
                && scene.canRetainViewerAt(player, px, pz);
    }

    private void scheduleCrossShardSwap(
            ManagedScene victim, ShardedEventLoop victimShard, ManagedScene candidate,
            UUID playerId, ViewerVisibility state
    ) {
        boolean first = state.enqueuePending(victimShard, victim, Reconcile.EVICT);
        if (!victimShard.tryExecute(() -> {
            if (first) reconcileBatch(playerId, state, victimShard);
            enqueueCandidateAfterSwap(candidate, playerId, state);
        }) && first) state.takePending(victimShard);
    }

    private void enqueue(ShardedEventLoop shard, ManagedScene scene, Reconcile request, UUID id, ViewerVisibility state) {
        if (!state.enqueuePending(shard, scene, request)) return;
        if (!shard.tryExecute(() -> reconcileBatch(id, state, shard))) state.takePending(shard);
    }

    private void enqueueCandidateAfterSwap(ManagedScene candidate, UUID playerId, ViewerVisibility state) {
        if (currentViewerState(playerId) != state || !candidate.isAlive()) return;
        ShardedEventLoop candShard = candidate.ownerShard();
        if (candShard != null) {
            enqueue(candShard, candidate, Reconcile.CHECK, playerId, state);
            return;
        }
        spatial.eventLoops().executeFor(playerId, () -> claimUnpinnedAfterSwap(candidate, playerId, state));
    }

    private void claimUnpinnedAfterSwap(ManagedScene candidate, UUID playerId, ViewerVisibility state) {
        if (currentViewerState(playerId) != state) return;
        Player player = spatial.playerOf(playerId);
        UUID worldId = spatial.worldIdOf(playerId);
        if (player == null || worldId == null) return;
        Object readyConn = delivery.resolveReady(player, spatial.connectionOf(playerId));
        double px = spatial.resolveX(playerId, player), pz = spatial.resolveZ(playerId, player);
        if (readyConn != null && !Double.isNaN(px) && !Double.isNaN(pz)) {
            claimOnOwnerShard(candidate, playerId, state, player, readyConn, worldId, px, pz);
        }
    }

    private void reconcileBatch(UUID id, ViewerVisibility state, ShardedEventLoop shard) {
        Map<ManagedScene, Reconcile> batch = state.takePending(shard);
        if (batch == null || currentViewerState(id) != state) return;
        Player player = spatial.playerOf(id);
        UUID world = spatial.worldIdOf(id);
        if (player == null || world == null) return;
        double x = spatial.resolveX(id, player), z = spatial.resolveZ(id, player);
        Object readyConn = delivery.resolveReady(player, spatial.connectionOf(id));
        IntArrayList removed = null;
        for (var entry : batch.entrySet()) {
            ManagedScene scene = entry.getKey();
            if (!scene.viewers().contains(id)) continue;
            if (entry.getValue() == Reconcile.CHECK && isRetainedScene(scene, id, player, world, x, z)) continue;
            if (state.detach(id, scene) && readyConn != null) {
                if (removed == null) removed = new IntArrayList(4);
                scene.appendRemoveIds(removed);
            }
        }
        finishBatch(id, state, batch, player, readyConn, world, x, z, removed);
    }

    private void finishBatch(
            UUID id, ViewerVisibility state, Map<ManagedScene, Reconcile> batch,
            Player player, @Nullable Object readyConn, UUID worldId, double px, double pz,
            @Nullable IntArrayList removed
    ) {
        if (readyConn == null || currentViewerState(id) != state) return;
        if (removed != null) delivery.sendSingle(player, readyConn, new ClientboundRemoveEntitiesPacket(removed));
        if (Double.isNaN(px) || Double.isNaN(pz)) return;
        for (var entry : batch.entrySet()) {
            if (entry.getValue() != Reconcile.EVICT) claimOnOwnerShard(entry.getKey(), id, state, player, readyConn, worldId, px, pz);
        }
    }

    private void claimOnOwnerShard(
            ManagedScene scene, UUID playerId, ViewerVisibility state,
            Player player, Object readyConn, UUID worldId, double px, double pz
    ) {
        if (!canClaimOnOwnerShard(scene, playerId, player, worldId, px, pz)) return;
        ViewerEntry added = claimViewer(
                scene, playerId, state, player, readyConn, px, pz,
                () -> currentViewerState(playerId) == state && spatial.isTracked(playerId)
        );
        if (added == null) {
            added = retryAfterConcurrentSwap(scene, playerId, state, player, readyConn, px, pz);
            if (added == null) return;
        }
        List<Packet<? super ClientGamePacketListener>> spawn = new ArrayList<>(scene.nodeCount() * 3);
        scene.appendSpawnPackets(spawn);
        if (!spawn.isEmpty()) delivery.sendBundle(player, readyConn, spawn);
    }

    private @Nullable ViewerEntry retryAfterConcurrentSwap(
            ManagedScene scene, UUID playerId, ViewerVisibility state,
            Player player, Object readyConn, double px, double pz
    ) {
        String group = resolveCountedGroup(scene, playerId);
        if (group == null) return null;
        SwapOutcome outcome = trySwapFartherVictim(scene, group, playerId, state, player, readyConn, px, pz);
        if (outcome != SwapOutcome.EVICTED_LOCAL) return null;
        return claimViewer(
                scene, playerId, state, player, readyConn, px, pz,
                () -> currentViewerState(playerId) == state && spatial.isTracked(playerId)
        );
    }

    private boolean canClaimOnOwnerShard(
            ManagedScene scene, UUID playerId, Player player, UUID worldId, double px, double pz
    ) {
        return scene.isAlive() && !scene.viewers().contains(playerId)
                && worldId.equals(scene.worldId())
                && spatial.hasSentChunk(playerId, player, worldId, scene.chunkKey())
                && scene.canSeeAt(player, px, pz);
    }

    private @Nullable ViewerVisibility currentViewerState(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(viewerKey) : null;
    }

    private @Nullable ManagedScene findFartherSwapVictim(
            ViewerVisibility state, ManagedScene candidate, String group, double px, double pz
    ) {
        double cdx = candidate.x() - px;
        double cdz = candidate.z() - pz;
        double threshold = Math.sqrt(cdx * cdx + cdz * cdz) + SWAP_HYSTERESIS_BLOCKS;
        double worstDistSq = threshold * threshold;
        ManagedScene victim = null;
        for (Map.Entry<ManagedScene, ViewerEntry> item : state.visibleScenes.entrySet()) {
            if (!group.equals(item.getValue().quotaGroup())) continue;
            ManagedScene existing = item.getKey();
            double dx = existing.x() - px;
            double dz = existing.z() - pz;
            double distSq = dx * dx + dz * dz;
            if (distSq > worstDistSq) {
                worstDistSq = distSq;
                victim = existing;
            }
        }
        return victim;
    }

    private static List<ManagedScene> collectExcessFarthest(
            ViewerVisibility state, String group, int excess, double px, double pz,
            @Nullable List<ManagedScene> out
    ) {
        List<ScoredScene> scored = new ArrayList<>(excess + 8);
        for (Map.Entry<ManagedScene, ViewerEntry> item : state.visibleScenes.entrySet()) {
            if (!group.equals(item.getValue().quotaGroup())) continue;
            ManagedScene s = item.getKey();
            double dx = s.x() - px;
            double dz = s.z() - pz;
            scored.add(new ScoredScene(s, dx * dx + dz * dz));
        }
        if (scored.size() <= excess) {
            return appendAll(scored, out);
        }
        scored.sort(Comparator.comparingDouble(ScoredScene::distSq).reversed());
        List<ManagedScene> target = out != null ? out : new ArrayList<>(excess);
        for (int i = 0; i < excess; i++) target.add(scored.get(i).scene());
        return target;
    }

    private static List<ManagedScene> appendAll(List<ScoredScene> scored, @Nullable List<ManagedScene> out) {
        List<ManagedScene> target = out != null ? out : new ArrayList<>(scored.size());
        for (int i = 0, n = scored.size(); i < n; i++) target.add(scored.get(i).scene());
        return target;
    }

    private static void requireGroup(String budgetGroup) {
        Objects.requireNonNull(budgetGroup, "budgetGroup");
        if (budgetGroup.isBlank()) {
            throw new IllegalArgumentException("budgetGroup must not be blank");
        }
    }
}

package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.protocol.VirtualInteraction;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Package-private live state for a single virtual scene group tracked by {@link SceneEngine}.
 * Mutations run on the owning region tick thread while viewer membership and spatial snapshots are
 * strictly lock-free and Folia-safe for concurrent Netty/shard visibility reconciliation.
 */
@ThreadSafe
final class ManagedScene implements SceneHandle {

    static final double EXIT_HYSTERESIS_BLOCKS = 6.0D;

    record Pose(double x, double y, double z, float yaw, float pitch) {}
    record ViewerEntry(UUID playerId, Player player, @Nullable Connection connection) {}

    private final SceneEngine engine;
    private final World world;
    private final UUID worldId;
    private final int[] entityIds;
    private final UUID[] entityUuids;
    private final SceneSpec[] nodes;
    private final boolean[] nodeLocalized;
    private final double viewRadiusBlocks, viewRadiusSq, exitRadiusSq;
    private final VecDeltaCodec anchorCodec = new VecDeltaCodec();
    private final ConcurrentHashMap<UUID, ViewerEntry> viewers = new ConcurrentHashMap<>(8);
    private final AtomicBoolean alive = new AtomicBoolean(true);

    private volatile double x, y, z;
    private volatile float yaw, pitch, headYaw;
    private byte packedYaw, packedPitch, packedHeadYaw;
    private volatile long chunkKey;
    private volatile boolean anyLocalized;
    private volatile @Nullable Predicate<Player> visibilityFilter;

    ManagedScene(SceneEngine engine, World world, Pose pose, int[] entityIds, SceneSpec[] nodes, double viewRadiusBlocks) {
        this.engine = engine; this.world = world; this.worldId = world.getUID();
        this.x = pose.x(); this.y = pose.y(); this.z = pose.z();
        this.yaw = pose.yaw(); this.pitch = pose.pitch(); this.headYaw = pose.yaw();
        this.packedYaw = Mth.packDegrees(pose.yaw());
        this.packedPitch = Mth.packDegrees(pose.pitch());
        this.packedHeadYaw = this.packedYaw;
        this.entityIds = entityIds; this.nodes = nodes;
        this.entityUuids = new UUID[entityIds.length];
        this.nodeLocalized = new boolean[nodes.length];
        boolean localized = false;
        for (int i = 0; i < entityIds.length; i++) {
            this.entityUuids[i] = UUID.randomUUID();
            localized |= (this.nodeLocalized[i] = SceneMetadataCodec.requiresPerViewerLocale(nodes[i]));
        }
        this.anyLocalized = localized;
        this.viewRadiusBlocks = viewRadiusBlocks;
        this.viewRadiusSq = viewRadiusBlocks * viewRadiusBlocks;
        double exitRadius = viewRadiusBlocks + EXIT_HYSTERESIS_BLOCKS;
        this.exitRadiusSq = exitRadius * exitRadius;
        this.anchorCodec.setBase(new Vec3(x, y, z));
        this.chunkKey = PackedPos.packChunkFromBlock((int) Math.floor(x), (int) Math.floor(z));
    }

    UUID worldId() { return worldId; }
    long chunkKey() { return chunkKey; }
    double viewRadiusBlocks() { return viewRadiusBlocks; }
    boolean isAnyLocalized() { return anyLocalized; }
    int[] rawEntityIds() { return entityIds; }
    Collection<ViewerEntry> viewerEntries() { return viewers.values(); }
    boolean hasViewer(UUID playerId) { return viewers.containsKey(playerId); }

    @Override public World world() { return world; }
    @Override public double x() { return x; }
    @Override public double y() { return y; }
    @Override public double z() { return z; }
    @Override public float yaw() { return yaw; }
    @Override public float pitch() { return pitch; }
    @Override public float headYaw() { return headYaw; }
    @Override public int nodeCount() { return nodes.length; }
    @Override public int[] entityIds() { return entityIds.clone(); }
    @Override public int viewerCount() { return viewers.size(); }
    @Override public boolean isAlive() { return alive.get(); }

    boolean tryAddViewer(UUID playerId, Player player, @Nullable Connection connection) {
        if (!alive.get()) return false;
        ViewerEntry entry = new ViewerEntry(playerId, player, connection);
        if (viewers.putIfAbsent(playerId, entry) != null) return false;
        if (!alive.get()) { viewers.remove(playerId, entry); return false; }
        return true;
    }

    boolean tryRemoveViewer(UUID playerId) { return viewers.remove(playerId) != null; }

    List<ViewerEntry> drainViewers() {
        List<ViewerEntry> drained = new ArrayList<>(viewers.size());
        for (UUID id : viewers.keySet()) { ViewerEntry r = viewers.remove(id); if (r != null) drained.add(r); }
        return drained;
    }

    boolean canSeeAt(Player player, double px, double pz) { return checkVisibility(player, px, pz, viewRadiusSq); }

    /** Applies {@link #EXIT_HYSTERESIS_BLOCKS} cushion to prevent boundary spawn/despawn thrashing. */
    boolean canRetainViewerAt(Player player, double px, double pz) { return checkVisibility(player, px, pz, exitRadiusSq); }

    private boolean checkVisibility(Player player, double px, double pz, double maxDistSq) {
        if (!alive.get() || !player.isOnline()) return false;
        double dx = px - this.x, dz = pz - this.z;
        if (dx * dx + dz * dz > maxDistSq) return false;
        Predicate<Player> filter = this.visibilityFilter;
        return filter == null || filter.test(player);
    }

    void appendSpawnPackets(List<Packet<? super ClientGamePacketListener>> out) {
        double sx = this.x, sy = this.y, sz = this.z;
        float syaw = this.yaw, spitch = this.pitch, shead = this.headYaw;
        for (int i = 0; i < nodes.length; i++) {
            SceneMetadataCodec.appendSpawnPackets(entityIds[i], entityUuids[i], sx, sy, sz, syaw, spitch, shead, nodes[i], out);
        }
    }

    void appendRemoveIds(IntArrayList out) { for (int id : entityIds) out.add(id); }

    @Override @TickThreadOnly
    public void move(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch) {
        move(nextX, nextY, nextZ, nextYaw, nextPitch, nextYaw);
    }

    @Override @TickThreadOnly
    public void move(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch, float nextHeadYaw) {
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, nextX, nextZ);
        byte nextPy = Mth.packDegrees(nextYaw), nextPp = Mth.packDegrees(nextPitch), nextPh = Mth.packDegrees(nextHeadYaw);
        boolean bodyRotChanged = nextPy != this.packedYaw || nextPp != this.packedPitch;
        boolean headRotChanged = nextPh != this.packedHeadYaw;
        VecDelta delta = advanceAnchorPosition(nextX, nextY, nextZ);
        this.yaw = nextYaw; this.pitch = nextPitch; this.headYaw = nextHeadYaw;
        this.packedYaw = nextPy; this.packedPitch = nextPp; this.packedHeadYaw = nextPh;
        if (delta == VecDelta.ZERO) {
            if ((bodyRotChanged || headRotChanged) && !viewers.isEmpty()) {
                broadcastMoveTo(viewers.values(), VecDelta.ZERO, bodyRotChanged, headRotChanged);
            }
            return;
        }
        long prevChunk = this.chunkKey;
        long nextChunk = PackedPos.packChunkFromBlock((int) Math.floor(this.x), (int) Math.floor(this.z));
        this.chunkKey = nextChunk;
        if (prevChunk != nextChunk) engine.relocateScene(this, prevChunk, nextChunk);
        engine.syncSceneAfterMove(this, delta, bodyRotChanged, headRotChanged);
    }

    @Override @TickThreadOnly
    public void rotateHead(float nextHeadYaw) {
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, x, z);
        byte nextPh = Mth.packDegrees(nextHeadYaw);
        boolean headRotChanged = nextPh != this.packedHeadYaw;
        this.headYaw = nextHeadYaw; this.packedHeadYaw = nextPh;
        if (headRotChanged && !viewers.isEmpty()) broadcastHeadOnly(viewers.values(), nextHeadYaw);
    }

    private @Nullable VecDelta advanceAnchorPosition(double nextX, double nextY, double nextZ) {
        Vec3 target = new Vec3(nextX, nextY, nextZ);
        long qdx = anchorCodec.encodeX(target), qdy = anchorCodec.encodeY(target), qdz = anchorCodec.encodeZ(target);
        if (qdx == 0L && qdy == 0L && qdz == 0L) return VecDelta.ZERO;
        VecDelta delta = anchorCodec.tryEncode(target);
        if (delta != null) {
            Vec3 q = anchorCodec.decode(qdx, qdy, qdz);
            anchorCodec.setBase(q);
            this.x = q.x; this.y = q.y; this.z = q.z;
            return delta;
        }
        anchorCodec.setBase(target);
        this.x = nextX; this.y = nextY; this.z = nextZ;
        return null;
    }

    private static final SceneAction[] NO_ACTIONS = new SceneAction[0];

    @Override @TickThreadOnly public void updateNode(int index, SceneSpec nextSpec) { updateAndAct(index, nextSpec, NO_ACTIONS); }

    @Override @TickThreadOnly
    public void updateAndAct(int index, SceneSpec nextSpec, SceneAction... actions) {
        Objects.requireNonNull(nextSpec, "nextSpec");
        Objects.requireNonNull(actions, "actions");
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, x, z);
        checkNodeIndex(index);
        SceneSpec prev = nodes[index];
        SceneMetadataDiff.validateSameNodeType(prev, nextSpec);
        nodes[index] = nextSpec;
        boolean localized = nodeLocalized[index];
        if (SceneMetadataDiff.textReferenceChanged(prev, nextSpec)) {
            localized = SceneMetadataCodec.requiresPerViewerLocale(nextSpec);
            if (localized != nodeLocalized[index]) { nodeLocalized[index] = localized; recomputeAnyLocalized(); }
        }
        updateInteractionRoute(entityIds[index], prev.interactionHandler(), nextSpec.interactionHandler());
        if (viewers.isEmpty()) return;
        var batch = SceneMetadataDiff.appendActions(entityIds[index],
                SceneMetadataDiff.buildNodeDiffBatch(entityIds[index], x, y, z, yaw, pitch, headYaw, prev, nextSpec), actions);
        if (batch != null && !batch.isEmpty()) {
            dispatchBatch(viewers.values(), batch, localized && SceneMetadataDiff.containsMetadataPacket(batch));
        }
    }

    @Override @TickThreadOnly
    public void triggerAction(int index, SceneAction action) {
        Objects.requireNonNull(action, "action");
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, x, z);
        checkNodeIndex(index);
        if (!viewers.isEmpty()) engine.delivery().broadcastSingle(viewers.values(), NativeEntityAccessors.buildActionPacket(entityIds[index], action), false);
    }

    @Override @TickThreadOnly
    public void triggerActions(int index, List<SceneAction> actions) {
        Objects.requireNonNull(actions, "actions");
        if (!alive.get() || actions.isEmpty()) return;
        engine.ensureWorldTickThread(world, x, z);
        checkNodeIndex(index);
        if (viewers.isEmpty()) return;
        int entityId = entityIds[index];
        if (actions.size() == 1) { engine.delivery().broadcastSingle(viewers.values(), NativeEntityAccessors.buildActionPacket(entityId, actions.get(0)), false); return; }
        dispatchBatch(viewers.values(), SceneMetadataDiff.buildActionBatch(entityId, actions), false);
    }

    @Override @TickThreadOnly
    public void setVisibilityFilter(@Nullable Predicate<Player> filter) {
        if (alive.get()) engine.ensureWorldTickThread(world, x, z);
        this.visibilityFilter = filter;
        if (alive.get()) engine.refreshVisibility(this);
    }

    @Override public void close() { if (alive.compareAndSet(true, false)) engine.destroyScene(this); }

    void broadcastMoveTo(Collection<ViewerEntry> targets, @Nullable VecDelta delta, boolean bodyRotChanged, boolean headRotChanged) {
        if (targets.isEmpty()) return;
        if (delta == VecDelta.ZERO && !bodyRotChanged) { broadcastHeadOnly(targets, this.headYaw); return; }
        double sx = this.x, sy = this.y, sz = this.z;
        float syaw = this.yaw, spitch = this.pitch, shead = this.headYaw;
        if (nodes.length == 1 && (!SceneActorCodec.hasHeadRotation(nodes[0]) || (delta != null && !headRotChanged))) {
            engine.delivery().broadcastSingle(targets, SceneMetadataCodec.buildStepPacket(entityIds[0], sx, sy, sz, syaw, spitch, delta, bodyRotChanged, nodes[0].localOffset()), false);
            return;
        }
        dispatchBatch(targets, SceneMetadataDiff.buildMoveBatch(entityIds, nodes, sx, sy, sz, syaw, spitch, shead, delta, bodyRotChanged, headRotChanged), false);
    }

    private void broadcastHeadOnly(Collection<ViewerEntry> targets, float targetHeadYaw) {
        if (nodes.length == 1) {
            if (SceneActorCodec.hasHeadRotation(nodes[0])) engine.delivery().broadcastSingle(targets, SceneMetadataCodec.buildRotateHeadPacket(entityIds[0], targetHeadYaw), false);
            return;
        }
        dispatchBatch(targets, SceneMetadataDiff.buildHeadBatch(entityIds, nodes, targetHeadYaw), false);
    }

    private void dispatchBatch(Collection<ViewerEntry> targets, List<Packet<? super ClientGamePacketListener>> batch, boolean localized) {
        int size = batch.size();
        if (size == 0) return;
        if (size == 1) engine.delivery().broadcastSingle(targets, batch.get(0), localized);
        else engine.delivery().broadcastBundle(targets, batch, localized);
    }

    private void recomputeAnyLocalized() {
        for (boolean flag : nodeLocalized) { if (flag) { this.anyLocalized = true; return; } }
        this.anyLocalized = false;
    }

    private void updateInteractionRoute(int entityId, @Nullable Consumer<VirtualInteraction> prev, @Nullable Consumer<VirtualInteraction> next) {
        if (prev == next) return;
        if (next != null) engine.ingress().registerEntity(entityId, next); else engine.ingress().unregisterEntity(entityId);
    }

    private void checkNodeIndex(int index) {
        if (index < 0 || index >= nodes.length) throw new IndexOutOfBoundsException("Node index " + index + " out of bounds for " + nodes.length);
    }
}

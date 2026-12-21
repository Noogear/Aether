package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.protocol.VirtualInteraction;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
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
    private final double viewRadiusBlocks;
    private final double viewRadiusSq;
    private final double exitRadiusSq;
    private final VecDeltaCodec anchorCodec = new VecDeltaCodec();
    private final ConcurrentHashMap<UUID, ViewerEntry> viewers = new ConcurrentHashMap<>(8);
    private final AtomicBoolean alive = new AtomicBoolean(true);

    private volatile double x, y, z;
    private volatile float yaw, pitch;
    private volatile long chunkKey;
    private volatile boolean anyLocalized;
    private volatile @Nullable Predicate<Player> visibilityFilter;

    ManagedScene(SceneEngine engine, World world, Pose pose, int[] entityIds, SceneSpec[] nodes, double viewRadiusBlocks) {
        this.engine = engine; this.world = world; this.worldId = world.getUID();
        this.x = pose.x(); this.y = pose.y(); this.z = pose.z();
        this.yaw = pose.yaw(); this.pitch = pose.pitch();
        this.entityIds = entityIds;
        this.entityUuids = new UUID[entityIds.length];
        this.nodeLocalized = new boolean[nodes.length];
        boolean localized = false;
        for (int i = 0; i < entityIds.length; i++) {
            this.entityUuids[i] = UUID.randomUUID();
            boolean hasTranslations = SceneMetadataCodec.requiresPerViewerLocale(nodes[i]);
            this.nodeLocalized[i] = hasTranslations;
            localized |= hasTranslations;
        }
        this.anyLocalized = localized;
        this.nodes = nodes;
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
    @Override public int nodeCount() { return nodes.length; }
    @Override public int[] entityIds() { return entityIds.clone(); }
    @Override public int viewerCount() { return viewers.size(); }
    @Override public boolean isAlive() { return alive.get(); }

    boolean tryAddViewer(UUID playerId, Player player, @Nullable Connection connection) {
        if (!alive.get()) return false;
        ViewerEntry entry = new ViewerEntry(playerId, player, connection);
        if (viewers.putIfAbsent(playerId, entry) != null) return false;
        if (!alive.get()) {
            viewers.remove(playerId, entry);
            return false;
        }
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
        float syaw = this.yaw, spitch = this.pitch;
        for (int i = 0; i < nodes.length; i++) {
            SceneMetadataCodec.appendSpawnPackets(entityIds[i], entityUuids[i], sx, sy, sz, syaw, spitch, nodes[i], out);
        }
    }

    void appendRemoveIds(IntArrayList out) { for (int id : entityIds) out.add(id); }

    @Override
    @TickThreadOnly
    public void move(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch) {
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, nextX, nextZ);
        long prevChunk = this.chunkKey;
        boolean rotChanged = Mth.packDegrees(nextYaw) != Mth.packDegrees(this.yaw)
                || Mth.packDegrees(nextPitch) != Mth.packDegrees(this.pitch);
        VecDelta delta = advanceAnchorPosition(nextX, nextY, nextZ);
        this.yaw = nextYaw;
        this.pitch = nextPitch;
        long nextChunk = PackedPos.packChunkFromBlock((int) Math.floor(this.x), (int) Math.floor(this.z));
        this.chunkKey = nextChunk;
        if (prevChunk != nextChunk) engine.relocateScene(this, prevChunk, nextChunk);
        if (delta == VecDelta.ZERO && !rotChanged) return;
        engine.syncSceneAfterMove(this, delta, rotChanged);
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

    @Override
    @TickThreadOnly
    public void updateNode(int index, SceneSpec nextSpec) {
        Objects.requireNonNull(nextSpec, "nextSpec");
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, x, z);
        checkNodeIndex(index);
        SceneSpec prev = nodes[index];
        validateSameNodeType(prev, nextSpec);
        nodes[index] = nextSpec;
        boolean localized = SceneMetadataCodec.requiresPerViewerLocale(nextSpec);
        nodeLocalized[index] = localized;
        recomputeAnyLocalized();
        updateInteractionRoute(entityIds[index], prev.interactionHandler(), nextSpec.interactionHandler());
        broadcastNodeDiff(index, prev, nextSpec, localized);
    }

    @Override
    @TickThreadOnly
    public void triggerAction(int index, SceneAction action) {
        Objects.requireNonNull(action, "action");
        if (!alive.get()) return;
        engine.ensureWorldTickThread(world, x, z);
        checkNodeIndex(index);
        if (viewers.isEmpty()) return;
        engine.delivery().broadcastSingle(viewers.values(), NativeEntityAccessors.buildActionPacket(entityIds[index], action), false);
    }

    @Override
    @TickThreadOnly
    public void triggerActions(int index, List<SceneAction> actions) {
        Objects.requireNonNull(actions, "actions");
        if (!alive.get() || actions.isEmpty()) return;
        engine.ensureWorldTickThread(world, x, z);
        checkNodeIndex(index);
        if (viewers.isEmpty()) return;
        int entityId = entityIds[index];
        if (actions.size() == 1) {
            engine.delivery().broadcastSingle(viewers.values(), NativeEntityAccessors.buildActionPacket(entityId, actions.get(0)), false);
            return;
        }
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(actions.size());
        for (int i = 0, n = actions.size(); i < n; i++) {
            batch.add(NativeEntityAccessors.buildActionPacket(entityId, Objects.requireNonNull(actions.get(i), "action")));
        }
        engine.delivery().broadcastBundle(viewers.values(), batch, false);
    }

    @Override
    @TickThreadOnly
    public void setVisibilityFilter(@Nullable Predicate<Player> filter) {
        if (alive.get()) engine.ensureWorldTickThread(world, x, z);
        this.visibilityFilter = filter;
        if (alive.get()) engine.refreshVisibility(this);
    }

    @Override
    public void close() { if (alive.compareAndSet(true, false)) engine.destroyScene(this); }

    void broadcastMoveTo(List<ViewerEntry> targets, @Nullable VecDelta delta, boolean rotChanged) {
        if (targets.isEmpty()) return;
        double sx = this.x, sy = this.y, sz = this.z;
        float syaw = this.yaw, spitch = this.pitch;
        if (nodes.length == 1 && !SceneActorCodec.hasHeadRotation(nodes[0])) {
            engine.delivery().broadcastSingle(targets,
                    SceneMetadataCodec.buildStepPacket(entityIds[0], sx, sy, sz, syaw, spitch, delta, rotChanged, nodes[0].localOffset()), false);
            return;
        }
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(nodes.length + 1);
        for (int i = 0; i < nodes.length; i++) {
            SceneMetadataCodec.appendMovePackets(entityIds[i], sx, sy, sz, syaw, spitch, delta, rotChanged, nodes[i], batch);
        }
        engine.delivery().broadcastBundle(targets, batch, false);
    }

    private void recomputeAnyLocalized() {
        for (boolean flag : nodeLocalized) { if (flag) { this.anyLocalized = true; return; } }
        this.anyLocalized = false;
    }

    private void updateInteractionRoute(int entityId, @Nullable Consumer<VirtualInteraction> prev, @Nullable Consumer<VirtualInteraction> next) {
        if (prev == next) return;
        if (next != null) engine.ingress().registerEntity(entityId, next);
        else engine.ingress().unregisterEntity(entityId);
    }

    private void broadcastNodeDiff(int index, SceneSpec prev, SceneSpec next, boolean localized) {
        if (viewers.isEmpty()) return;
        List<Packet<? super ClientGamePacketListener>> batch =
                SceneMetadataDiff.buildNodeDiffBatch(entityIds[index], x, y, z, yaw, pitch, prev, next);
        if (batch == null || batch.isEmpty()) return;
        boolean hasMeta = false;
        for (int i = 0, n = batch.size(); i < n; i++) {
            if (batch.get(i) instanceof ClientboundSetEntityDataPacket) { hasMeta = true; break; }
        }
        boolean useLocalized = localized && hasMeta;
        if (batch.size() == 1) engine.delivery().broadcastSingle(viewers.values(), batch.get(0), useLocalized);
        else engine.delivery().broadcastBundle(viewers.values(), batch, useLocalized);
    }

    private static void validateSameNodeType(SceneSpec prev, SceneSpec next) {
        if (prev.getClass() != next.getClass()) {
            throw new IllegalArgumentException("Cannot change node type from " + prev.getClass().getSimpleName());
        }
        if (prev instanceof SceneSpec.MobNode pm && next instanceof SceneSpec.MobNode nm && pm.entityType() != nm.entityType()) {
            throw new IllegalArgumentException("Cannot change MobNode EntityType from " + pm.entityType() + " to " + nm.entityType());
        }
    }

    private void checkNodeIndex(int index) {
        if (index < 0 || index >= nodes.length) throw new IndexOutOfBoundsException("Node index " + index + " out of bounds for " + nodes.length);
    }
}

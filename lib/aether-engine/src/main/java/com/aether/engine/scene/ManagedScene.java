package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.VirtualInteraction;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.kyori.adventure.sound.Sound;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.VecDelta;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Package-private orchestrator for a single virtual scene group tracked by {@link SceneEngine}.
 * Composes {@link SceneAnchorState} (pose/quantization), {@link SceneNodeLayout} (mounts/visibility/nodes),
 * and {@link SceneViewerState} (viewers/filters/deadband) under a single-writer lock-free contract.
 */
@ThreadSafe
final class ManagedScene implements SceneHandle {

    static final double EXIT_HYSTERESIS_BLOCKS = SceneViewerState.EXIT_HYSTERESIS_BLOCKS;
    private static final SceneAction[] NO_ACTIONS = new SceneAction[0];

    static final class ViewerEntry {
        private final UUID playerId;
        private final Player player;
        private final @Nullable Connection connection;
        private volatile boolean ready;
        ViewerEntry(UUID pid, Player p, @Nullable Connection c, boolean ready) {
            this.playerId = pid;
            this.player = p;
            this.connection = c;
            this.ready = ready;
        }
        UUID playerId() { return playerId; }
        Player player() { return player; }
        @Nullable Connection connection() { return connection; }
        boolean isReady() { return ready; }
        void markReady() { this.ready = true; }
    }

    private final SceneEngine engine;
    private final @Nullable ShardedEventLoop ownerShard;
    private final World world;
    private final UUID worldId;
    private final int[] entityIds;
    private final UUID[] entityUuids;
    private final AtomicReferenceArray<SceneSpec> nodes;
    private final SceneAnchorState anchor;
    private final SceneNodeLayout layout;
    private final SceneViewerState viewerState;
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final AtomicLong mutationEpoch = new AtomicLong();

    ManagedScene(
            SceneEngine engine, @Nullable ShardedEventLoop ownerShard, World world, SceneAnchorState anchor,
            int[] entityIds, SceneSpec[] initialNodes, double viewRadiusBlocks
    ) {
        this.engine = engine;
        this.ownerShard = ownerShard;
        this.world = world;
        this.worldId = world.getUID();
        this.entityIds = entityIds;
        this.nodes = new AtomicReferenceArray<>(initialNodes);
        this.anchor = anchor;
        this.layout = new SceneNodeLayout(initialNodes);
        this.viewerState = new SceneViewerState(viewRadiusBlocks);
        this.entityUuids = new UUID[entityIds.length];
        for (int i = 0; i < entityIds.length; i++) {
            this.entityUuids[i] = UUID.randomUUID();
        }
    }

    @Nullable ShardedEventLoop ownerShard() { return ownerShard; }
    UUID worldId() { return worldId; }
    long chunkKey() { return anchor.chunkKey(); }
    long mutationEpoch() { return mutationEpoch.getAcquire(); }
    boolean isAnyLocalized() { return layout.isAnyLocalized(); }
    int[] rawEntityIds() { return entityIds; }
    SceneViewerState viewers() { return viewerState; }
    void appendRemoveIds(IntArrayList out) { for (int id : entityIds) out.add(id); }
    @Nullable ViewerEntry tryAddViewer(UUID pid, Player p, @Nullable Connection c, boolean ready) { return viewerState.tryAdd(alive, pid, p, c, ready); }
    boolean canSeeAt(Player p, double px, double pz) { return viewerState.canSeeAt(alive.get(), anchor.x(), anchor.z(), p, px, pz); }
    boolean canRetainViewerAt(Player p, double px, double pz) { return viewerState.canRetainAt(alive.get(), anchor.x(), anchor.z(), p, px, pz); }

    void appendSpawnPackets(List<Packet<? super ClientGamePacketListener>> out) {
        SceneAnchorState.PoseSnapshot p = anchor.snapshot();
        layout.appendGroupSpawn(entityIds, entityUuids, nodes, p.x(), p.y(), p.z(), p.yaw(), p.pitch(), p.headYaw(), engine.externalMounts(), out);
    }

    void appendResyncPackets(List<Packet<? super ClientGamePacketListener>> out) {
        SceneAnchorState.PoseSnapshot p = anchor.snapshot();
        layout.appendResync(entityIds, nodes, p.x(), p.y(), p.z(), p.yaw(), p.pitch(), p.headYaw(), engine.externalMounts(), out);
    }

    @Override public World world() { return world; }
    @Override public double x() { return anchor.x(); }
    @Override public double y() { return anchor.y(); }
    @Override public double z() { return anchor.z(); }
    @Override public float yaw() { return anchor.yaw(); }
    @Override public float pitch() { return anchor.pitch(); }
    @Override public float headYaw() { return anchor.headYaw(); }
    @Override public int nodeCount() { return nodes.length(); }
    @Override public int[] entityIds() { return entityIds.clone(); }
    @Override public int viewerCount() { return viewerState.count(); }
    @Override public boolean isAlive() { return alive.get(); }
    @Override
    public void close() {
        if (alive.compareAndSet(true, false)) {
            layout.closeExternalMount();
            bumpMutation();
            engine.destroyScene(this);
        }
    }
    @Override public void move(double nx, double ny, double nz, float nyaw, float npitch) { move(nx, ny, nz, nyaw, npitch, nyaw); }
    @Override public void updateNode(int index, SceneSpec nextSpec) { updateAndAct(index, nextSpec, NO_ACTIONS); }
    @Override
    public boolean isNodeVisible(int index) {
        java.util.Objects.checkIndex(index, nodes.length());
        return !layout.isHidden(index);
    }
    @Override
    public void setVisibilityFilter(@Nullable Predicate<Player> filter) {
        viewerState.setFilter(filter);
        refreshVisibility();
    }

    @Override
    public void refreshVisibility() {
        if (!alive.get()) return;
        if (ownerShard != null && ownerShard.isRunning() && !ownerShard.inEventLoop()) {
            ownerShard.execute(() -> { if (alive.get()) engine.refreshVisibility(this); });
            return;
        }
        engine.refreshVisibility(this);
    }

    @Override
    public void move(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch, float nextHeadYaw) {
        if (!alive.get()) return;
        SceneAnchorState.MoveStep step = anchor.advance(nextX, nextY, nextZ, nextYaw, nextPitch, nextHeadYaw);
        if (step.delta() != VecDelta.ZERO || step.bodyRotChanged() || step.headRotChanged()) bumpMutation();
        if (step.delta() == VecDelta.ZERO) {
            if ((step.bodyRotChanged() || step.headRotChanged()) && !viewerState.isEmpty()) {
                broadcastMoveTo(viewerState.entries(), VecDelta.ZERO, step.bodyRotChanged(), step.headRotChanged());
            }
            return;
        }
        if (step.chunkChanged()) engine.relocateScene(this, step.prevChunkKey(), step.nextChunkKey());
        engine.syncSceneAfterMove(this, step.delta(), step.bodyRotChanged(), step.headRotChanged(), step.chunkChanged());
    }

    @Override
    public void rotateHead(float nextHeadYaw) {
        if (alive.get() && anchor.advanceHeadYaw(nextHeadYaw)) {
            bumpMutation();
            if (!viewerState.isEmpty()) broadcastHeadOnly(viewerState.entries(), nextHeadYaw);
        }
    }

    @Override
    public void updateAndAct(int index, SceneSpec nextSpec, SceneAction... actions) {
        Objects.requireNonNull(nextSpec, "nextSpec");
        Objects.requireNonNull(actions, "actions");
        if (!ensureLiveNode(index)) return;
        SceneSpec prev = nodes.get(index);
        SceneMetadataDiff.validateSameNodeType(prev, nextSpec);
        nodes.set(index, nextSpec);
        bumpMutation();
        boolean localized = layout.refreshNodeLocale(index, prev, nextSpec);
        if (layout.isHidden(index)) return;
        updateInteractionRoute(entityIds[index], prev.interactionHandler(), nextSpec.interactionHandler());
        if (viewerState.isEmpty()) return;
        var diff = SceneMetadataDiff.buildNodeDiffBatch(
                entityIds[index], anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), anchor.pitch(), anchor.headYaw(), prev, nextSpec
        );
        var batch = SceneMetadataDiff.appendActions(entityIds[index], diff, actions);
        if (batch != null && !batch.isEmpty()) {
            engine.delivery().dispatchBatch(viewerState.entries(), batch, localized && SceneMetadataDiff.containsMetadataPacket(batch));
        }
    }

    @Override
    public void triggerAction(int index, SceneAction action) {
        Objects.requireNonNull(action, "action");
        if (ensureLiveNode(index) && !layout.isHidden(index) && !viewerState.isEmpty()) {
            engine.delivery().broadcastSingle(viewerState.entries(), NativeEntityAccessors.buildActionPacket(entityIds[index], action), false);
        }
    }

    @Override
    public void triggerActions(int index, List<SceneAction> actions) {
        Objects.requireNonNull(actions, "actions");
        if (actions.isEmpty() || !ensureLiveNode(index) || layout.isHidden(index) || viewerState.isEmpty()) return;
        int id = entityIds[index];
        if (actions.size() == 1) engine.delivery().broadcastSingle(viewerState.entries(), NativeEntityAccessors.buildActionPacket(id, actions.get(0)), false);
        else engine.delivery().dispatchBatch(viewerState.entries(), SceneMetadataDiff.buildActionBatch(id, actions), false);
    }

    @Override
    public void mountNodes(int vehicleIndex, int... passengerIndices) {
        Objects.requireNonNull(passengerIndices, "passengerIndices");
        if (!ensureLiveNode(vehicleIndex)) return;
        var pkts = layout.setPassengers(vehicleIndex, passengerIndices, entityIds);
        if (pkts != null) {
            bumpMutation();
            engine.delivery().dispatchBatch(viewerState.entries(), pkts, false);
        }
    }

    @Override
    public void mountOnExternalEntity(int externalVehicleEntityId, int... nodeIndices) {
        Objects.requireNonNull(nodeIndices, "nodeIndices");
        if (!alive.get()) return;
        var pkts = layout.setExternalMount(
                externalVehicleEntityId, nodeIndices, entityIds,
                viewerId -> alive.get() && viewerState.contains(viewerId), engine.externalMounts()
        );
        if (pkts != null) {
            bumpMutation();
            engine.delivery().dispatchBatch(viewerState.entries(), pkts, false);
        }
    }

    @Override
    public void unmountFromExternalEntity() {
        if (!alive.get()) return;
        var pkts = layout.clearExternalMount(
                entityIds, nodes, anchor.x(), anchor.y(), anchor.z(),
                anchor.yaw(), anchor.pitch(), anchor.headYaw(), engine.externalMounts()
        );
        if (pkts != null) {
            bumpMutation();
            engine.delivery().dispatchBatch(viewerState.entries(), pkts, false);
        }
    }

    @Override
    public int externalVehicleEntityId() {
        return layout.externalVehicleEntityId();
    }

    @Override public void moveNode(int index, double nextX, double nextY, double nextZ) {
        if (!ensureLiveNode(index)) return;
        var pkt = layout.moveNode(index, entityIds[index], nextX, nextY, nextZ, nodes.get(index), anchor.x(), anchor.y(), anchor.z());
        if (pkt != null) {
            bumpMutation();
            if (!viewerState.isEmpty()) engine.delivery().broadcastSingle(viewerState.entries(), pkt, false);
        }
    }

    @Override public void resetNodeToAnchor(int index) {
        if (!ensureLiveNode(index)) return;
        var pkt = layout.resetNodeToAnchor(index, entityIds[index], anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), anchor.pitch(), nodes.get(index));
        if (pkt != null) {
            bumpMutation();
            if (!viewerState.isEmpty()) engine.delivery().broadcastSingle(viewerState.entries(), pkt, false);
        }
    }

    @Override public void setNodeVisible(int index, boolean visible) {
        if (!ensureLiveNode(index) || !layout.setHidden(index, !visible, entityIds)) return;
        bumpMutation();
        Consumer<VirtualInteraction> handler = nodes.get(index).interactionHandler();
        if (!visible) {
            layout.syncExternalHide(index, entityIds, engine.externalMounts());
            if (handler != null) engine.ingress().unregisterEntity(entityIds[index]);
            if (!viewerState.isEmpty()) engine.delivery().broadcastSingle(viewerState.entries(), new ClientboundRemoveEntitiesPacket(entityIds[index]), false);
            return;
        }
        if (handler != null) engine.ingress().registerEntity(entityIds[index], handler);
        if (!viewerState.isEmpty()) {
            engine.delivery().dispatchBatch(
                    viewerState.entries(),
                    layout.buildShowNodeBatch(index, entityIds, entityUuids, nodes, anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), anchor.pitch(), anchor.headYaw(), engine.externalMounts()),
                    layout.isNodeLocalized(index)
            );
        }
    }

    @Override public void emitParticle(double px, double py, double pz, ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(style, "style");
        if (!alive.get() || viewerState.isEmpty()) return;
        var options = EngineInternals.cachedParticleOptions(spec, spec.particle(), spec.data());
        var packet = EngineInternals.buildParticlePacket(
                px, py, pz, options, spec.isLongDistance(),
                style.spreadX(), style.spreadY(), style.spreadZ(), style.speed(), style.count()
        );
        engine.delivery().broadcastSingle(viewerState.entries(), packet, false);
    }

    @Override public void emitSound(double sx, double sy, double sz, Sound sound) {
        Objects.requireNonNull(sound, "sound");
        if (alive.get() && !viewerState.isEmpty()) engine.delivery().broadcastSingle(viewerState.entries(), NativeEntityAccessors.buildSoundPacket(sx, sy, sz, sound), false);
    }

    void broadcastMoveTo(Collection<ViewerEntry> targets, @Nullable VecDelta delta, boolean bodyRotChanged, boolean headRotChanged) {
        if (targets.isEmpty()) return;
        if (delta == VecDelta.ZERO && !bodyRotChanged) {
            broadcastHeadOnly(targets, anchor.headYaw());
            return;
        }
        double sx = anchor.x(), sy = anchor.y(), sz = anchor.z();
        float syaw = anchor.yaw(), spitch = anchor.pitch(), shead = anchor.headYaw();
        if (nodes.length() == 1 && !layout.isSkippedByAnchorMove(0)) {
            SceneSpec sole = nodes.get(0);
            if (!SceneActorCodec.hasHeadRotation(sole) || (delta != null && !headRotChanged)) {
                var step = SceneMetadataCodec.buildStepPacket(entityIds[0], sx, sy, sz, syaw, spitch, delta, bodyRotChanged, sole.localOffset());
                engine.delivery().broadcastSingle(targets, step, false);
                return;
            }
        }
        engine.delivery().dispatchBatch(targets, layout.buildMoveBatch(entityIds, nodes, sx, sy, sz, syaw, spitch, shead, delta, bodyRotChanged, headRotChanged), false);
    }

    private void broadcastHeadOnly(Collection<ViewerEntry> targets, float targetHeadYaw) {
        if (nodes.length() == 1) {
            if (!layout.isHidden(0) && SceneActorCodec.hasHeadRotation(nodes.get(0))) {
                engine.delivery().broadcastSingle(targets, SceneMetadataCodec.buildRotateHeadPacket(entityIds[0], targetHeadYaw), false);
            }
            return;
        }
        engine.delivery().dispatchBatch(targets, layout.buildHeadBatch(entityIds, nodes, targetHeadYaw), false);
    }

    private void bumpMutation() { mutationEpoch.setRelease(mutationEpoch.getPlain() + 1L); }

    private boolean ensureLiveNode(int index) {
        if (!alive.get()) return false;
        java.util.Objects.checkIndex(index, nodes.length());
        return true;
    }

    private void updateInteractionRoute(int entityId, @Nullable Consumer<VirtualInteraction> prev, @Nullable Consumer<VirtualInteraction> next) {
        if (prev == next) return;
        if (next != null) engine.ingress().registerEntity(entityId, next);
        else engine.ingress().unregisterEntity(entityId);
    }

    @Override public java.util.Set<java.util.UUID> viewerIds() { return viewerState.ids(); }

    @Override public boolean acceptsInteraction(UUID viewer, int entityId) {
        return viewerState.contains(viewer) && layout.isVisibleEntity(entityIds, entityId);
    }
}

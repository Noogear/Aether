package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.SceneViewerState.ViewerEntry;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.kyori.adventure.sound.Sound;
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
 * Composes {@link SceneAnchorState}, {@link SceneNodeLayout}, {@link SceneViewerState}, and
 * optional {@link SceneMoveLodState}, and delegates structural morphing to {@link SceneNodeMorpher}.
 */
@ThreadSafe
final class ManagedScene implements SceneHandle {

    static final double EXIT_HYSTERESIS_BLOCKS = SceneViewerState.EXIT_HYSTERESIS_BLOCKS;
    private static final SceneAction[] NO_ACTIONS = new SceneAction[0];

    private final SceneEngine engine;
    private final @Nullable ShardedEventLoop ownerShard;
    private final @Nullable UUID ownerId;
    private final @Nullable String budgetGroup;
    private final @Nullable SceneMoveLodState moveLod;
    private final World world;
    private final UUID worldId;
    private final SceneAnchorState anchor;
    private final SceneViewerState viewerState;
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private volatile @Nullable Registration ownerLifetime;
    private final AtomicLong mutationEpoch = new AtomicLong();
    private final Object morphLock = new Object();
    private volatile SceneNodeLayout.NodeGroup nodeState;

    ManagedScene(
            SceneEngine engine, @Nullable ShardedEventLoop ownerShard, World world, SceneAnchorState anchor,
            int[] entityIds, SceneSpec[] initialNodes, SceneOptions options
    ) {
        this.engine = engine;
        this.ownerShard = ownerShard;
        this.ownerId = options.ownerId();
        this.budgetGroup = options.budgetGroup();
        this.moveLod = options.moveLod().isEnabled() ? new SceneMoveLodState(options.moveLod(), options.ownerId(), anchor) : null;
        this.world = world;
        this.worldId = world.getUID();
        this.anchor = anchor;
        this.viewerState = new SceneViewerState(options.viewRadiusBlocks());
        UUID[] uuids = new UUID[entityIds.length];
        for (int i = 0; i < entityIds.length; i++) uuids[i] = UUID.randomUUID();
        this.nodeState = new SceneNodeLayout.NodeGroup(entityIds, uuids, new AtomicReferenceArray<>(initialNodes), new SceneNodeLayout(initialNodes));
    }

    @Nullable ShardedEventLoop ownerShard() { return ownerShard; }
    @Nullable UUID ownerId() { return ownerId; }
    @Nullable String budgetGroup() { return budgetGroup; }
    UUID worldId() { return worldId; }
    long chunkKey() { return anchor.chunkKey(); }
    long mutationEpoch() { return mutationEpoch.getAcquire(); }
    boolean isAnyLocalized() { return nodeState.layout().isAnyLocalized(); }
    int[] rawEntityIds() { return nodeState.entityIds(); }
    SceneViewerState viewers() { return viewerState; }
    void appendRemoveIds(IntArrayList out) { for (int id : nodeState.entityIds()) out.add(id); }

    @Nullable ViewerEntry tryAddViewer(UUID pid, Player p, Object c, boolean ready) {
        return viewerState.tryAdd(alive, pid, p, c, ready);
    }

    void classifyNewViewer(ViewerEntry entry, double px, double pz) {
        if (moveLod != null) moveLod.classifyNewViewer(entry, mutationEpoch.getAcquire(), anchor.x(), anchor.z(), px, pz);
    }

    boolean canSeeAt(Player p, double px, double pz) { return viewerState.canSeeAt(alive.get(), anchor.x(), anchor.z(), p, px, pz); }
    boolean canRetainViewerAt(Player p, double px, double pz) { return viewerState.canRetainAt(alive.get(), anchor.x(), anchor.z(), p, px, pz); }

    void appendSpawnPackets(List<Packet<? super ClientGamePacketListener>> out) {
        SceneAnchorState.PoseSnapshot p = anchor.snapshot();
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        ns.layout().appendGroupSpawn(ns.entityIds(), ns.entityUuids(), ns.nodes(), p.x(), p.y(), p.z(), p.yaw(), p.pitch(), p.headYaw(), engine.externalMounts(), out);
    }

    void appendResyncPackets(List<Packet<? super ClientGamePacketListener>> out) {
        SceneAnchorState.PoseSnapshot p = anchor.snapshot();
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        ns.layout().appendResync(ns.entityIds(), ns.nodes(), p.x(), p.y(), p.z(), p.yaw(), p.pitch(), p.headYaw(), engine.externalMounts(), out);
    }

    @Override public World world() { return world; }
    @Override public double x() { return anchor.x(); }
    @Override public double y() { return anchor.y(); }
    @Override public double z() { return anchor.z(); }
    @Override public float yaw() { return anchor.yaw(); }
    @Override public float pitch() { return anchor.pitch(); }
    @Override public float headYaw() { return anchor.headYaw(); }
    @Override public int nodeCount() { return nodeState.nodes().length(); }
    @Override public int[] entityIds() { return nodeState.entityIds().clone(); }
    @Override public int viewerCount() { return viewerState.count(); }
    @Override public boolean isAlive() { return alive.get(); }
    @Override public int externalVehicleEntityId() { return nodeState.layout().externalVehicleEntityId(); }
    @Override public java.util.Set<UUID> viewerIds() { return viewerState.ids(); }

    @Override
    public boolean acceptsInteraction(UUID viewer, int entityId) {
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        return viewerState.contains(viewer) && ns.layout().isVisibleEntity(ns.entityIds(), entityId);
    }

    void bindOwner() {
        if (ownerShard == null) return;
        var lifetime = ownerShard.onStop(this::close);
        ownerLifetime = lifetime;
        if (!alive.get()) lifetime.close();
    }

    @Override
    public void close() {
        if (alive.compareAndSet(true, false)) {
            var lifetime = ownerLifetime;
            if (lifetime != null) lifetime.close();
            synchronized (morphLock) { nodeState.layout().closeExternalMount(); }
            bumpMutation();
            engine.destroyScene(this);
        }
    }

    @Override public void move(double nx, double ny, double nz, float nyaw, float npitch) { move(nx, ny, nz, nyaw, npitch, nyaw); }
    @Override public void updateNode(int index, SceneSpec nextSpec) { updateAndAct(index, nextSpec, NO_ACTIONS); }

    @Override
    public void morphNodes(List<SceneSpec> nextNodes) {
        Objects.requireNonNull(nextNodes, "nextNodes");
        if (nextNodes.isEmpty()) throw new IllegalArgumentException("Scene group requires at least one SceneSpec node");
        SceneNodeMorpher.MorphOutcome outcome;
        synchronized (morphLock) {
            if (!alive.get()) return;
            SceneNodeLayout.NodeGroup prev = this.nodeState;
            SceneAnchorState.PoseSnapshot p = anchor.snapshot();
            outcome = SceneNodeMorpher.buildMorphOutcome(
                    snapshotSpecs(prev.nodes()), prev.entityIds(), prev.entityUuids(), prev.layout(), nextNodes,
                    p.x(), p.y(), p.z(), p.yaw(), p.pitch(), p.headYaw(),
                    () -> engine.allocateVirtualEntityId(world), engine.externalMounts()
            );
            this.nodeState = new SceneNodeLayout.NodeGroup(outcome.entityIds(), outcome.entityUuids(), outcome.nodes(), outcome.layout());
            bumpMutation();
        }
        applyMorphSideEffects(outcome);
    }

    @Override
    public boolean isNodeVisible(int index) {
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        Objects.checkIndex(index, ns.nodes().length());
        return !ns.layout().isHidden(index);
    }

    @Override
    public void setVisibilityFilter(@Nullable Predicate<Player> filter) {
        viewerState.setFilter(filter);
        refreshVisibility();
    }

    @Override
    public void refreshVisibility() {
        if (!alive.get()) return;
        if (ownerShard != null && !ownerShard.inEventLoop()) {
            ownerShard.tryExecute(() -> { if (alive.get()) engine.refreshVisibility(this); });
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
            if (!viewerState.isEmpty()) {
                if (step.bodyRotChanged() || step.headRotChanged()) {
                    broadcastMoveTo(viewerState.entries(), VecDelta.ZERO, step.bodyRotChanged(), step.headRotChanged());
                } else if (moveLod != null && moveLod.hasPendingFarDelta()) {
                    moveLod.flushPendingFarNow(engine.delivery(), nodeState, anchor, mutationEpoch.getPlain(), viewerState.entries(), engine.spatial());
                }
            }
            return;
        }
        if (step.chunkChanged()) engine.relocateScene(this, step.prevChunkKey(), step.nextChunkKey());
        engine.syncSceneAfterMove(this, step.delta(), step.bodyRotChanged(), step.headRotChanged(), step.chunkChanged());
    }

    @Override
    public void rotateHead(float nextHeadYaw) {
        if (!alive.get() || !anchor.advanceHeadYaw(nextHeadYaw)) return;
        bumpMutation();
        if (viewerState.isEmpty()) return;
        if (moveLod != null) {
            moveLod.dispatchHeadOnly(engine.delivery(), nodeState, anchor, mutationEpoch.getPlain(), viewerState.entries(), engine.spatial(), nextHeadYaw);
        } else {
            engine.delivery().broadcastHead(viewerState.entries(), nodeState, nextHeadYaw);
        }
    }

    @Override
    public void updateAndAct(int index, SceneSpec nextSpec, SceneAction... actions) {
        Objects.requireNonNull(nextSpec, "nextSpec");
        Objects.requireNonNull(actions, "actions");
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(index);
        if (ns == null) return;
        SceneSpec prev = ns.nodes().get(index);
        SceneMetadataDiff.validateSameNodeType(prev, nextSpec);
        ns.nodes().set(index, nextSpec);
        bumpMutation();
        boolean localized = ns.layout().refreshNodeLocale(index, prev, nextSpec);
        if (ns.layout().isHidden(index)) return;
        updateInteractionRoute(ns.entityIds()[index], prev.interactionHandler(), nextSpec.interactionHandler());
        if (viewerState.isEmpty()) return;
        var diff = SceneMetadataDiff.buildNodeDiffBatch(
                ns.entityIds()[index], anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), anchor.pitch(), anchor.headYaw(), prev, nextSpec
        );
        var batch = SceneMetadataDiff.appendActions(ns.entityIds()[index], diff, actions);
        if (batch != null && !batch.isEmpty()) {
            engine.delivery().dispatchBatch(viewerState.entries(), batch, localized && SceneMetadataDiff.containsMetadataPacket(batch));
        }
    }

    @Override
    public void triggerAction(int index, SceneAction action) {
        Objects.requireNonNull(action, "action");
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(index);
        if (ns != null && !ns.layout().isHidden(index) && !viewerState.isEmpty()) {
            engine.delivery().broadcastSingle(viewerState.entries(), NativeEntityAccessors.buildActionPacket(ns.entityIds()[index], action), false);
        }
    }

    @Override
    public void triggerActions(int index, List<SceneAction> actions) {
        Objects.requireNonNull(actions, "actions");
        if (actions.isEmpty()) return;
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(index);
        if (ns == null || ns.layout().isHidden(index) || viewerState.isEmpty()) return;
        int id = ns.entityIds()[index];
        if (actions.size() == 1) engine.delivery().broadcastSingle(viewerState.entries(), NativeEntityAccessors.buildActionPacket(id, actions.get(0)), false);
        else engine.delivery().dispatchBatch(viewerState.entries(), SceneMetadataDiff.buildActionBatch(id, actions), false);
    }

    @Override
    public void mountNodes(int vehicleIndex, int... passengerIndices) {
        Objects.requireNonNull(passengerIndices, "passengerIndices");
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(vehicleIndex);
        if (ns == null) return;
        var pkts = ns.layout().setPassengers(vehicleIndex, passengerIndices, ns.entityIds());
        if (pkts != null) {
            bumpMutation();
            engine.delivery().dispatchBatch(viewerState.entries(), pkts, false);
        }
    }

    @Override
    public void mountOnExternalEntity(int externalVehicleEntityId, int... nodeIndices) {
        Objects.requireNonNull(nodeIndices, "nodeIndices");
        if (!alive.get()) return;
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        var pkts = ns.layout().setExternalMount(
                externalVehicleEntityId, nodeIndices, ns.entityIds(),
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
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        var pkts = ns.layout().clearExternalMount(
                ns.entityIds(), ns.nodes(), anchor.x(), anchor.y(), anchor.z(),
                anchor.yaw(), anchor.pitch(), anchor.headYaw(), engine.externalMounts()
        );
        if (pkts != null) {
            bumpMutation();
            engine.delivery().dispatchBatch(viewerState.entries(), pkts, false);
        }
    }

    @Override
    public void moveNode(int index, double nextX, double nextY, double nextZ) {
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(index);
        if (ns == null) return;
        var pkt = ns.layout().moveNode(index, ns.entityIds()[index], nextX, nextY, nextZ, ns.nodes().get(index), anchor.x(), anchor.y(), anchor.z());
        if (pkt == null) return;
        bumpMutation();
        if (viewerState.isEmpty()) return;
        if (moveLod != null) {
            moveLod.dispatchDetachedMove(engine.delivery(), viewerState.entries(), engine.spatial(), anchor.x(), anchor.z(), pkt);
        } else {
            engine.delivery().broadcastSingle(viewerState.entries(), pkt, false);
        }
    }

    @Override
    public void resetNodeToAnchor(int index) {
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(index);
        if (ns == null) return;
        var pkt = ns.layout().resetNodeToAnchor(index, ns.entityIds()[index], anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), anchor.pitch(), ns.nodes().get(index));
        if (pkt != null) {
            bumpMutation();
            if (!viewerState.isEmpty()) engine.delivery().broadcastSingle(viewerState.entries(), pkt, false);
        }
    }

    @Override
    public void setNodeVisible(int index, boolean visible) {
        SceneNodeLayout.NodeGroup ns = ensureLiveNode(index);
        if (ns == null || !ns.layout().setHidden(index, !visible, ns.entityIds())) return;
        bumpMutation();
        Consumer<VirtualInteraction> handler = ns.nodes().get(index).interactionHandler();
        if (!visible) {
            ns.layout().syncExternalHide(index, ns.entityIds(), engine.externalMounts());
            if (handler != null) engine.ingress().unregisterEntity(ns.entityIds()[index]);
            if (!viewerState.isEmpty()) engine.delivery().broadcastSingle(viewerState.entries(), new ClientboundRemoveEntitiesPacket(ns.entityIds()[index]), false);
            return;
        }
        if (handler != null) engine.ingress().registerEntity(ns.entityIds()[index], handler);
        if (!viewerState.isEmpty()) {
            engine.delivery().dispatchBatch(
                    viewerState.entries(),
                    ns.layout().buildShowNodeBatch(index, ns.entityIds(), ns.entityUuids(), ns.nodes(), anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), anchor.pitch(), anchor.headYaw(), engine.externalMounts()),
                    ns.layout().isNodeLocalized(index)
            );
        }
    }

    @Override
    public void emitParticle(double px, double py, double pz, ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style) {
        if (alive.get()) {
            engine.delivery().emitParticle(
                    engine.spatial(), engine.particleBudget(), engine.particleAccess(),
                    viewerState, ownerId, px, py, pz, spec, style
            );
        }
    }

    @Override
    public void emitSound(double sx, double sy, double sz, Sound sound) {
        Objects.requireNonNull(sound, "sound");
        if (alive.get() && !viewerState.isEmpty()) {
            engine.delivery().broadcastSingle(viewerState.entries(), NativeEntityAccessors.buildSoundPacket(sx, sy, sz, sound), false);
        }
    }

    void broadcastMoveTo(Collection<ViewerEntry> targets, @Nullable VecDelta delta, boolean bodyRotChanged, boolean headRotChanged) {
        if (moveLod != null) {
            moveLod.dispatchMove(engine.delivery(), nodeState, anchor, mutationEpoch.getPlain(), targets, engine.spatial(), delta, bodyRotChanged, headRotChanged);
            return;
        }
        engine.delivery().broadcastAnchorMove(targets, nodeState, anchor, delta, bodyRotChanged, headRotChanged);
    }

    private void applyMorphSideEffects(SceneNodeMorpher.MorphOutcome outcome) {
        if (outcome.unregisterIds().length > 0) engine.ingress().unregisterEntities(outcome.unregisterIds());
        if (outcome.registerIds().length > 0) engine.ingress().applyRouteDiff(outcome.registerIds(), outcome.registerHandlers(), new int[0]);
        if (!outcome.packets().isEmpty() && !viewerState.isEmpty()) {
            engine.delivery().dispatchBatch(viewerState.entries(), outcome.packets(), outcome.layout().isAnyLocalized());
        }
    }

    private static SceneSpec[] snapshotSpecs(AtomicReferenceArray<SceneSpec> nodes) {
        SceneSpec[] arr = new SceneSpec[nodes.length()];
        for (int i = 0; i < arr.length; i++) arr[i] = nodes.get(i);
        return arr;
    }

    private void bumpMutation() { mutationEpoch.setRelease(mutationEpoch.getPlain() + 1L); }

    private SceneNodeLayout.@Nullable NodeGroup ensureLiveNode(int index) {
        if (!alive.get()) return null;
        SceneNodeLayout.NodeGroup ns = this.nodeState;
        Objects.checkIndex(index, ns.nodes().length());
        return ns;
    }

    private void updateInteractionRoute(int entityId, @Nullable Consumer<VirtualInteraction> prev, @Nullable Consumer<VirtualInteraction> next) {
        if (prev == next) return;
        if (next != null) engine.ingress().registerEntity(entityId, next);
        else engine.ingress().unregisterEntity(entityId);
    }
}

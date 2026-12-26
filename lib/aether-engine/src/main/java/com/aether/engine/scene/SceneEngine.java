package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.ParticleAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.VecDelta;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Unified virtual scene engine (Display holograms, floating items/blocks, interactive hitboxes,
 * pets, minions, and virtual NPCs) powered by {@link PlayerSpatialService}, {@link ParticleBudget},
 * per-viewer budget group quotas, distance-tiered movement LOD, and lock-free virtual entity IDs.
 */
@ThreadSafe
public final class SceneEngine implements AutoCloseable {

    public static final double DEFAULT_VIEW_RADIUS = 48.0D;
    /** Defers the first viewer scan until the caller installs the final visibility filter. */
    public static final Predicate<Player> INITIALLY_HIDDEN = ignored -> false;
    /** Lock-free positive ID band [536,870,912 .. 1,073,741,823] isolated from vanilla 1+ and plugin MAX_VALUE-. */
    static final int VIRTUAL_ID_MIN = 0x2000_0000;
    private static final int VIRTUAL_ID_MASK = 0x1FFF_FFFF;

    private final SceneDelivery delivery;
    private final ProtocolPipeline ingress;
    private final SessionRegistry sessions;
    private final ExternalMountAccess externalMounts;
    private final SpatialTrackAccess spatial;
    private final ParticleBudget particleBudget;
    private final ParticleAccess particleAccess;
    private final boolean ownsParticleBudget;
    private final SceneTracker tracker;
    private final AtomicInteger nextVirtualEntityId = new AtomicInteger(VIRTUAL_ID_MIN | VIRTUAL_ID_MASK);
    private final ToIntFunction<World> entityIdAllocator;
    private final Set<ManagedScene> activeScenes = ConcurrentHashMap.newKeySet();
    private final LifecycleListener lifecycleListener = new LifecycleListener();

    public SceneEngine(
            PacketTransport transport,
            ProtocolPipeline pipeline,
            PlayerSpatialService spatialService,
            ParticleBudget particleBudget
    ) {
        this(
                new SceneDelivery.Native(
                        Objects.requireNonNull(transport, "transport"),
                        transport.sessions().requireCapability(NativePacketAccess.class)
                ),
                pipeline,
                spatialService,
                Objects.requireNonNull(particleBudget, "particleBudget"),
                null
        );
    }

    SceneEngine(
            SceneDelivery delivery,
            ProtocolPipeline pipeline,
            PlayerSpatialService spatialService,
            @Nullable ParticleBudget particleBudget,
            @Nullable ToIntFunction<World> entityIdAllocator
    ) {
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.ingress = Objects.requireNonNull(pipeline, "pipeline");
        this.sessions = pipeline.sessions();
        this.externalMounts = this.sessions.requireCapability(ExternalMountAccess.class);
        this.spatial = this.sessions.requireCapability(SpatialTrackAccess.class);
        this.ownsParticleBudget = particleBudget == null;
        this.particleBudget = particleBudget != null ? particleBudget : new ParticleBudget(this.sessions);
        this.particleAccess = this.sessions.requireCapability(ParticleAccess.class);
        this.tracker = new SceneTracker(this.delivery, this.spatial, this.sessions);
        this.entityIdAllocator = entityIdAllocator != null ? entityIdAllocator : this::allocateLockFreeEntityId;
        this.spatial.addInternalObserver(this.tracker);
    }

    /** Spawns a single-node virtual scene at {@code (x, y, z)} using {@link SceneOptions#DEFAULT}. */
    public SceneHandle spawn(World world, double x, double y, double z, SceneSpec spec) {
        return spawn(world, x, y, z, 0.0F, 0.0F, List.of(Objects.requireNonNull(spec, "spec")), SceneOptions.DEFAULT);
    }

    /** Spawns a composite multi-node virtual scene configured by {@link SceneOptions}. */
    public SceneHandle spawn(
            World world, double x, double y, double z, float yaw, float pitch,
            List<SceneSpec> nodeList, SceneOptions options
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(nodeList, "nodeList");
        Objects.requireNonNull(options, "options");
        if (nodeList.isEmpty()) {
            throw new IllegalArgumentException("Scene group requires at least one SceneSpec node");
        }
        UUID owner = options.ownerId();
        var shard = owner == null ? spatial.eventLoops().currentShard() : spatial.eventLoops().shardFor(owner);
        if (shard != null && !shard.isRunning()) throw new RejectedExecutionException("Scene shard stopped");
        SceneSpec[] nodes = nodeList.toArray(SceneSpec[]::new);
        int[] entityIds = allocateEntityIds(world, nodes);
        ManagedScene scene = new ManagedScene(
                this, shard,
                world,
                new SceneAnchorState(x, y, z, yaw, pitch),
                entityIds,
                nodes,
                options
        );
        Predicate<Player> visibilityFilter = options.visibilityFilter();
        if (visibilityFilter != null) scene.viewers().setFilter(visibilityFilter);
        activeScenes.add(scene);
        tracker.addScene(scene);
        scene.bindOwner();
        if (visibilityFilter == INITIALLY_HIDDEN) return scene;
        long topo = spatial.topologyVersion();
        spawnToNearbyViewers(scene, options.viewRadiusBlocks());
        scene.viewers().markSynced(scene.x(), scene.z(), topo);
        return scene;
    }

    /** Configures or updates the per-viewer visible cap for {@code budgetGroup} and reconciles live viewers. */
    public void setBudgetPolicy(String budgetGroup, SceneBudgetPolicy policy) {
        tracker.quotas().setPolicy(budgetGroup, policy);
        tracker.refreshAllViewers();
    }

    /** Removes the per-viewer cap for {@code budgetGroup} and reconciles live viewers. */
    public void clearBudgetPolicy(String budgetGroup) {
        tracker.quotas().clearPolicy(budgetGroup);
        tracker.refreshAllViewers();
    }

    /** Returns the active per-viewer cap for {@code budgetGroup}, or {@code null} if uncapped. */
    public @Nullable SceneBudgetPolicy budgetPolicy(String budgetGroup) {
        return tracker.quotas().policyOf(budgetGroup);
    }

    public void refreshViewer(UUID playerId) {
        tracker.refreshViewer(playerId);
    }

    public int activeSceneCount() { return activeScenes.size(); }

    /**
     * Executes multi-scene tick updates while coalescing all viewer packet writes into at most 1 Netty
     * {@code flush} syscall per viewer.
     */
    public void runInFrame(Runnable work) {
        delivery.runInFrame(Objects.requireNonNull(work, "work"));
    }

    /** Registers Bukkit world-unload cleanup hooks for this engine; close handle to unregister. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(lifecycleListener, owner);
        return () -> HandlerList.unregisterAll(lifecycleListener);
    }

    /** Closes all scenes belonging to {@code worldId} and purges its chunk buckets. */
    public void purgeWorld(UUID worldId) {
        Objects.requireNonNull(worldId, "worldId");
        for (ManagedScene scene : activeScenes) {
            if (worldId.equals(scene.worldId())) scene.close();
        }
        tracker.removeWorld(worldId);
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(lifecycleListener);
        spatial.removeInternalObserver(tracker);
        for (ManagedScene scene : List.copyOf(activeScenes)) scene.close();
        tracker.clear();
        activeScenes.clear();
        if (ownsParticleBudget) particleBudget.close();
    }

    private final class LifecycleListener implements Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onWorldUnload(WorldUnloadEvent event) { purgeWorld(event.getWorld().getUID()); }
    }

    SceneDelivery delivery() { return delivery; }
    ProtocolPipeline ingress() { return ingress; }
    ExternalMountAccess externalMounts() { return externalMounts; }
    SpatialTrackAccess spatial() { return spatial; }
    ParticleBudget particleBudget() { return particleBudget; }
    ParticleAccess particleAccess() { return particleAccess; }
    int allocateVirtualEntityId(World world) { return entityIdAllocator.applyAsInt(world); }

    void relocateScene(ManagedScene scene, long prevChunk, long nextChunk) {
        tracker.relocateScene(scene, prevChunk, nextChunk);
    }

    void syncSceneAfterMove(
            ManagedScene scene, @Nullable VecDelta delta,
            boolean bodyRotChanged, boolean headRotChanged, boolean chunkChanged
    ) {
        long topo = spatial.topologyVersion();
        SceneViewerState viewers = scene.viewers();
        if (!chunkChanged && viewers.canShortCircuitSync(scene.x(), scene.z(), topo)) {
            if (!viewers.isEmpty()) {
                scene.broadcastMoveTo(viewers.entries(), delta, bodyRotChanged, headRotChanged);
            }
            return;
        }
        if (!viewers.isEmpty()) {
            List<SceneViewerState.ViewerEntry> surviving = new ArrayList<>(viewers.count());
            evictStaleViewers(scene, surviving);
            if (!surviving.isEmpty()) scene.broadcastMoveTo(surviving, delta, bodyRotChanged, headRotChanged);
        }
        spawnToNearbyViewers(scene, viewers.viewRadiusBlocks());
        viewers.markSynced(scene.x(), scene.z(), topo);
    }

    void refreshVisibility(ManagedScene scene) {
        long topo = spatial.topologyVersion();
        evictStaleViewers(scene, null);
        spawnToNearbyViewers(scene, scene.viewers().viewRadiusBlocks());
        scene.viewers().markSynced(scene.x(), scene.z(), topo);
    }

    void destroyScene(ManagedScene scene) {
        activeScenes.remove(scene);
        tracker.removeScene(scene);
        ingress.unregisterEntities(scene.rawEntityIds());
        List<SceneViewerState.ViewerEntry> drained = scene.viewers().drainAll();
        if (drained.isEmpty()) return;
        for (SceneViewerState.ViewerEntry entry : drained) {
            tracker.unrecordVisibleScene(entry, scene);
        }
        delivery.broadcastSingle(drained, new ClientboundRemoveEntitiesPacket(scene.rawEntityIds()), false);
    }

    private int allocateLockFreeEntityId(World ignored) {
        return VIRTUAL_ID_MIN | (nextVirtualEntityId.getAndDecrement() & VIRTUAL_ID_MASK);
    }

    private void evictStaleViewers(ManagedScene scene, @Nullable List<SceneViewerState.ViewerEntry> survivingOut) {
        List<SceneViewerState.ViewerEntry> removed = null;
        SceneViewerState viewers = scene.viewers();
        for (SceneViewerState.ViewerEntry entry : viewers.entries()) {
            if (isViewerStillEligible(scene, entry)) {
                if (survivingOut != null) survivingOut.add(entry);
                continue;
            }
            if (viewers.remove(entry.playerId(), entry)) {
                tracker.unrecordVisibleScene(entry, scene);
                if (removed == null) removed = new ArrayList<>(4);
                removed.add(entry);
            }
        }
        if (removed != null && !removed.isEmpty()) {
            delivery.broadcastSingle(removed, new ClientboundRemoveEntitiesPacket(scene.rawEntityIds()), false);
        }
    }

    private boolean isViewerStillEligible(ManagedScene scene, SceneViewerState.ViewerEntry entry) {
        UUID pid = entry.playerId();
        double px = spatial.resolveX(pid, entry.player());
        double pz = spatial.resolveZ(pid, entry.player());
        return !Double.isNaN(px) && !Double.isNaN(pz)
                && spatial.hasSentChunk(pid, entry.player(), scene.worldId(), scene.chunkKey())
                && scene.canRetainViewerAt(entry.player(), px, pz);
    }

    private int[] allocateEntityIds(World world, SceneSpec[] nodes) {
        int[] ids = new int[nodes.length];
        for (int i = 0; i < nodes.length; i++) {
            int id = entityIdAllocator.applyAsInt(world);
            ids[i] = id;
            Consumer<VirtualInteraction> handler = nodes[i].interactionHandler();
            if (handler != null) ingress.registerEntity(id, handler);
        }
        return ids;
    }

    private void spawnToNearbyViewers(ManagedScene scene, double radius) {
        List<SceneViewerState.ViewerEntry> targets = new ArrayList<>(8);
        spatial.forEachTrackedInRadius(scene.worldId(), scene.x(), scene.z(), radius, pid -> {
            Player player = spatial.playerOf(pid);
            if (player != null) {
                tryClaimViewer(scene, pid, player, spatial.connectionOf(pid), targets);
            }
        });
        if (!targets.isEmpty()) dispatchSpawnBatch(scene, targets);
    }

    private void tryClaimViewer(
            ManagedScene scene, UUID pid, Player player, @Nullable Connection hintedConn, List<SceneViewerState.ViewerEntry> targets
    ) {
        if (scene.viewers().contains(pid) || !spatial.hasSentChunk(pid, player, scene.worldId(), scene.chunkKey())) return;
        double px = spatial.resolveX(pid, player);
        double pz = spatial.resolveZ(pid, player);
        if (Double.isNaN(px) || Double.isNaN(pz) || !scene.canSeeAt(player, px, pz)) return;
        Object readyConn = delivery.resolveReady(player, hintedConn);
        if (readyConn != null) {
            SceneViewerState.ViewerEntry added = tracker.tryClaimSceneViewer(scene, pid, player, readyConn, px, pz);
            if (added != null) targets.add(added);
        }
    }

    private void dispatchSpawnBatch(ManagedScene scene, List<SceneViewerState.ViewerEntry> targets) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(scene.nodeCount() * 3);
        scene.appendSpawnPackets(batch);
        if (batch.isEmpty()) return;
        boolean localized = scene.isAnyLocalized();
        delivery.runInFrame(() -> delivery.broadcastBundle(targets, batch, localized));
    }
}

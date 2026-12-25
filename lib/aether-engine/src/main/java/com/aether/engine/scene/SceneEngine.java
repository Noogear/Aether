package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.minecraft.core.particles.ParticleOptions;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Unified virtual scene engine (Display holograms, floating items/blocks, interactive hitboxes,
 * pets, minions, and virtual NPCs) powered by the shared {@link PlayerSpatialService} and lock-free
 * virtual entity IDs. Safe to drive from engine {@code ShardedEventLoop} shards or tick threads
 * without main-thread {@code PlayerMoveEvent} hooks or Folia region-boundary lock-in.
 */
@ThreadSafe
public final class SceneEngine implements AutoCloseable {

    public static final double DEFAULT_VIEW_RADIUS = 48.0D;
    /** Lock-free positive ID band [536,870,912 .. 1,073,741,823] isolated from vanilla 1+ and plugin MAX_VALUE-. */
    static final int VIRTUAL_ID_MIN = 0x2000_0000;
    private static final int VIRTUAL_ID_MASK = 0x1FFF_FFFF;

    private final SceneDelivery delivery;
    private final ProtocolPipeline ingress;
    private final SessionRegistry sessions;
    private final ExternalMountAccess externalMounts;
    private final SpatialTrackAccess spatial;
    /** Defers the first viewer scan until the caller installs the final visibility filter. */
    public static final Predicate<Player> INITIALLY_HIDDEN = ignored -> false;

    private final SceneTracker tracker;
    private final SceneOcclusionCulling occlusionCulling = new SceneOcclusionCulling();
    private final Cache<ParticleFx.ParticleSpec, ParticleOptions> particleCache =
            Caffeine.newBuilder().maximumSize(256).build();
    private final AtomicInteger nextVirtualEntityId = new AtomicInteger(VIRTUAL_ID_MIN | VIRTUAL_ID_MASK);
    private final ToIntFunction<World> entityIdAllocator;
    private final Set<ManagedScene> activeScenes = ConcurrentHashMap.newKeySet();
    private final LifecycleListener lifecycleListener = new LifecycleListener();

    public SceneEngine(PacketTransport transport, ProtocolPipeline pipeline, PlayerSpatialService spatialService) {
        this(
                new SceneDelivery.Native(
                        Objects.requireNonNull(transport, "transport"),
                        transport.sessions().requireCapability(NativePacketAccess.class)
                ),
                pipeline,
                spatialService,
                null
        );
    }

    SceneEngine(
            SceneDelivery delivery,
            ProtocolPipeline pipeline,
            PlayerSpatialService spatialService,
            @Nullable ToIntFunction<World> entityIdAllocator
    ) {
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.ingress = Objects.requireNonNull(pipeline, "pipeline");
        this.sessions = pipeline.sessions();
        this.externalMounts = this.sessions.requireCapability(ExternalMountAccess.class);
        this.spatial = this.sessions.requireCapability(SpatialTrackAccess.class);
        this.tracker = new SceneTracker(this.delivery, this.spatial, this.sessions);
        this.entityIdAllocator = entityIdAllocator != null ? entityIdAllocator : this::allocateLockFreeEntityId;
        this.spatial.addInternalObserver(this.tracker);
    }

    /** Spawns a single-node virtual display/hitbox/mob at {@code (x, y, z)} with default 48-block view range. */
    public SceneHandle spawn(World world, double x, double y, double z, SceneSpec spec) {
        return spawnGroup(world, x, y, z, 0.0F, 0.0F, List.of(spec), DEFAULT_VIEW_RADIUS);
    }

    /** Spawns a composite multi-node virtual scene sharing one anchor, chunk bucket, and lifecycle handle. */
    public SceneHandle spawnGroup(
            World world, double x, double y, double z, float yaw, float pitch,
            List<SceneSpec> nodeList, double viewRadiusBlocks
    ) {
        return spawnGroup(world, x, y, z, yaw, pitch, nodeList, viewRadiusBlocks, null);
    }

    /**
     * Spawns a composite multi-node virtual scene with an initial {@code visibilityFilter} applied
     * before initial viewer discovery (eliminates first-frame spawn/remove flashes for filtered viewers).
     */
    public SceneHandle spawnGroup(
            World world, double x, double y, double z, float yaw, float pitch,
            List<SceneSpec> nodeList, double viewRadiusBlocks,
            @Nullable Predicate<Player> visibilityFilter
    ) {
        return spawnOwned(null, world, x, y, z, yaw, pitch, nodeList, viewRadiusBlocks, visibilityFilter);
    }

    /** Pins scene updates to the given owner even when construction occurs on an entity thread. */
    public SceneHandle spawnOwned(@Nullable UUID owner, World world, double x, double y, double z,
                                  float yaw, float pitch, List<SceneSpec> nodeList, double viewRadiusBlocks,
                                  @Nullable Predicate<Player> visibilityFilter) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(nodeList, "nodeList");
        if (nodeList.isEmpty()) {
            throw new IllegalArgumentException("Scene group requires at least one SceneSpec node");
        }
        double clampedRadius = Math.max(4.0D, viewRadiusBlocks);
        SceneSpec[] nodes = nodeList.toArray(SceneSpec[]::new);
        int[] entityIds = allocateEntityIds(world, nodes);
        ManagedScene scene = new ManagedScene(
                this, owner == null ? spatial.eventLoops().currentShard() : spatial.eventLoops().shardFor(owner), world,
                new SceneAnchorState(x, y, z, yaw, pitch), entityIds, nodes, clampedRadius
        );
        if (visibilityFilter != null) scene.viewers().setFilter(visibilityFilter);
        activeScenes.add(scene);
        tracker.addScene(scene);
        if (visibilityFilter == INITIALLY_HIDDEN) return scene;
        long topo = spatial.topologyVersion();
        spawnToNearbyViewers(scene, clampedRadius);
        scene.viewers().markSynced(scene.x(), scene.z(), topo);
        return scene;
    }

    public void refreshViewer(UUID playerId) {
        tracker.refreshViewer(playerId);
    }

    public SceneOcclusionCulling occlusionCulling() { return occlusionCulling; }

    public int activeSceneCount() { return activeScenes.size(); }

    /**
     * Executes multi-scene tick updates while coalescing all viewer packet writes into at most 1 Netty
     * {@code flush} syscall per viewer (ideal for per-tick pet/NPC fleet updates).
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
        occlusionCulling.invalidateWorld(worldId);
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(lifecycleListener);
        spatial.removeInternalObserver(tracker);
        for (ManagedScene scene : List.copyOf(activeScenes)) scene.close();
        tracker.clear();
        occlusionCulling.clear();
        particleCache.invalidateAll();
        activeScenes.clear();
    }

    ParticleOptions resolveParticleOptions(ParticleFx.ParticleSpec spec) {
        if (spec.data() == null && spec.particle().getDataType() == Void.class) {
            return EngineInternals.nmsParticleOptions(spec.particle(), null);
        }
        return particleCache.get(spec, s -> EngineInternals.nmsParticleOptions(s.particle(), s.data()));
    }

    private final class LifecycleListener implements Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onWorldUnload(WorldUnloadEvent event) { purgeWorld(event.getWorld().getUID()); }
    }

    SceneDelivery delivery() { return delivery; }
    ProtocolPipeline ingress() { return ingress; }
    ExternalMountAccess externalMounts() { return externalMounts; }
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
            List<ManagedScene.ViewerEntry> surviving = new ArrayList<>(viewers.count());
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
        List<ManagedScene.ViewerEntry> drained = scene.viewers().drainAll();
        if (drained.isEmpty()) return;
        for (ManagedScene.ViewerEntry entry : drained) {
            tracker.unrecordVisibleScene(entry, scene);
        }
        delivery.broadcastSingle(drained, new ClientboundRemoveEntitiesPacket(scene.rawEntityIds()), false);
    }

    private int allocateLockFreeEntityId(World ignored) {
        return VIRTUAL_ID_MIN | (nextVirtualEntityId.getAndDecrement() & VIRTUAL_ID_MASK);
    }

    private void evictStaleViewers(ManagedScene scene, @Nullable List<ManagedScene.ViewerEntry> survivingOut) {
        List<ManagedScene.ViewerEntry> removed = null;
        SceneViewerState viewers = scene.viewers();
        for (ManagedScene.ViewerEntry entry : viewers.entries()) {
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

    private boolean isViewerStillEligible(ManagedScene scene, ManagedScene.ViewerEntry entry) {
        UUID pid = entry.playerId();
        double px = spatial.resolveX(pid, entry.player());
        double py = spatial.resolveY(pid, entry.player());
        double pz = spatial.resolveZ(pid, entry.player());
        return !Double.isNaN(px) && !Double.isNaN(pz)
                && spatial.hasSentChunk(pid, entry.player(), scene.worldId(), scene.chunkKey())
                && scene.canRetainViewerAt(entry.player(), px, py, pz);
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
        List<ManagedScene.ViewerEntry> targets = new ArrayList<>(8);
        spatial.forEachTrackedInRadius(scene.worldId(), scene.x(), scene.z(), radius, pid -> {
            Player player = spatial.playerOf(pid);
            if (player != null) {
                tryClaimViewer(scene, pid, player, spatial.connectionOf(pid), targets);
            }
        });
        if (!targets.isEmpty()) dispatchSpawnBatch(scene, targets);
    }

    private void tryClaimViewer(
            ManagedScene scene, UUID pid, Player player, @Nullable Connection hintedConn, List<ManagedScene.ViewerEntry> targets
    ) {
        if (scene.viewers().contains(pid) || !spatial.hasSentChunk(pid, player, scene.worldId(), scene.chunkKey())) return;
        double px = spatial.resolveX(pid, player);
        double py = spatial.resolveY(pid, player);
        double pz = spatial.resolveZ(pid, player);
        if (Double.isNaN(px) || Double.isNaN(pz) || !scene.canSeeAt(player, px, py, pz)) return;
        if (delivery.isReady(player, hintedConn)) {
            ManagedScene.ViewerEntry added = scene.tryAddViewer(pid, player, hintedConn, true);
            if (added != null && tracker.recordVisibleScene(added, scene)) targets.add(added);
        }
    }

    private void dispatchSpawnBatch(ManagedScene scene, List<ManagedScene.ViewerEntry> targets) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(scene.nodeCount() * 3);
        scene.appendSpawnPackets(batch);
        boolean localized = scene.isAnyLocalized();
        delivery.runInFrame(() -> delivery.broadcastBundle(targets, batch, localized));
    }
}

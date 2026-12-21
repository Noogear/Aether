package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolIngress;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.spatial.NearbyPlayerQuery;
import com.aether.engine.spatial.PlayerSpatialService;
import net.kyori.adventure.text.Component;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.VecDelta;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * Unified virtual scene engine (Display holograms, floating items/blocks, interactive hitboxes,
 * pets, minions, and virtual NPCs) powered by the shared {@link PlayerSpatialService} with zero
 * main-thread {@code PlayerMoveEvent} intrusion and full Folia concurrency safety.
 */
@ThreadSafe
public final class SceneEngine implements Listener, AutoCloseable {

    public static final double DEFAULT_VIEW_RADIUS = 48.0D;

    private final SceneDelivery delivery;
    private final ProtocolIngress ingress;
    private final PlayerSpatialService spatialService;
    private final SpatialTrackAccess spatial;
    private final SceneTracker tracker;
    private final ToIntFunction<World> entityIdAllocator;
    private final Set<ManagedScene> activeScenes = ConcurrentHashMap.newKeySet();

    public SceneEngine(PacketTransport transport, ProtocolIngress ingress, PlayerSpatialService spatialService) {
        this(
                new SceneDelivery.Native(
                        Objects.requireNonNull(transport, "transport"),
                        PacketTransport.internalAccess(transport)
                ),
                ingress,
                spatialService,
                world -> ((CraftWorld) world).getHandle().getNextEntityId()
        );
    }

    SceneEngine(
            SceneDelivery delivery,
            ProtocolIngress ingress,
            PlayerSpatialService spatialService,
            ToIntFunction<World> entityIdAllocator
    ) {
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.ingress = Objects.requireNonNull(ingress, "ingress");
        this.spatialService = Objects.requireNonNull(spatialService, "spatialService");
        this.spatial = PlayerSpatialService.internalAccess(spatialService);
        this.tracker = new SceneTracker(this.delivery, this.spatial);
        this.entityIdAllocator = Objects.requireNonNull(entityIdAllocator, "entityIdAllocator");
        this.spatial.addInternalObserver(this.tracker);
    }

    /** Spawns a single-node virtual display/hitbox/mob at {@code (x, y, z)} with default 48-block view range. */
    @TickThreadOnly
    public SceneHandle spawn(World world, double x, double y, double z, SceneSpec spec) {
        return spawnGroup(world, x, y, z, 0.0F, 0.0F, List.of(spec), DEFAULT_VIEW_RADIUS);
    }

    /** Convenience helper spawning a native MC 26.3 {@code TEXT_DISPLAY} hologram. */
    @TickThreadOnly
    public SceneHandle spawnHologram(World world, double x, double y, double z, Component text) {
        return spawn(world, x, y, z, SceneSpec.TextNode.simple(text));
    }

    /** Spawns a composite multi-node virtual scene sharing one anchor, chunk bucket, and lifecycle handle. */
    @TickThreadOnly
    public SceneHandle spawnGroup(
            World world, double x, double y, double z, float yaw, float pitch,
            List<SceneSpec> nodeList, double viewRadiusBlocks
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(nodeList, "nodeList");
        if (nodeList.isEmpty()) {
            throw new IllegalArgumentException("Scene group requires at least one SceneSpec node");
        }
        ensureWorldTickThread(world, x, z);
        double clampedRadius = Math.max(4.0D, viewRadiusBlocks);
        SceneSpec[] nodes = nodeList.toArray(SceneSpec[]::new);
        int[] entityIds = allocateEntityIds(world, nodes);
        ManagedScene scene = new ManagedScene(
                this, world, new ManagedScene.Pose(x, y, z, yaw, pitch), entityIds, nodes, clampedRadius
        );
        activeScenes.add(scene);
        tracker.addScene(scene);
        spawnToNearbyViewers(scene, clampedRadius);
        return scene;
    }

    public int activeSceneCount() { return activeScenes.size(); }
    public int trackedPlayerCount() { return spatialService.trackedPlayerCount(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        for (ManagedScene scene : activeScenes) {
            if (worldId.equals(scene.worldId())) scene.close();
        }
        tracker.removeWorld(worldId);
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        spatial.removeInternalObserver(tracker);
        for (ManagedScene scene : List.copyOf(activeScenes)) scene.close();
        tracker.clear();
        activeScenes.clear();
    }

    SceneDelivery delivery() { return delivery; }
    ProtocolIngress ingress() { return ingress; }

    void relocateScene(ManagedScene scene, long prevChunk, long nextChunk) {
        tracker.relocateScene(scene, prevChunk, nextChunk);
    }

    void syncSceneAfterMove(ManagedScene scene, @Nullable VecDelta delta, boolean rotChanged) {
        List<ManagedScene.ViewerEntry> surviving = new ArrayList<>(scene.viewerCount());
        evictStaleViewers(scene, surviving);
        if (!surviving.isEmpty()) scene.broadcastMoveTo(surviving, delta, rotChanged);
        spawnToNearbyViewers(scene, scene.viewRadiusBlocks());
    }

    void refreshVisibility(ManagedScene scene) {
        evictStaleViewers(scene, null);
        spawnToNearbyViewers(scene, scene.viewRadiusBlocks());
    }

    void destroyScene(ManagedScene scene) {
        activeScenes.remove(scene);
        tracker.removeScene(scene);
        ingress.unregisterEntities(scene.rawEntityIds());
        List<ManagedScene.ViewerEntry> drained = scene.drainViewers();
        if (drained.isEmpty()) return;
        for (ManagedScene.ViewerEntry entry : drained) {
            tracker.unrecordVisibleScene(entry.playerId(), scene);
        }
        delivery.broadcastSingle(drained, SceneMetadataCodec.buildRemovePacket(scene.rawEntityIds()), false);
    }

    void ensureWorldTickThread(World world, double x, double z) {
        if (world instanceof CraftWorld craft) {
            TickThread.ensureTickThread(craft.getHandle(), x, z, "SceneEngine mutations must run on owning region tick thread");
        }
    }

    private void evictStaleViewers(ManagedScene scene, @Nullable List<ManagedScene.ViewerEntry> survivingOut) {
        List<ManagedScene.ViewerEntry> removed = null;
        for (ManagedScene.ViewerEntry entry : scene.viewerEntries()) {
            if (isViewerStillEligible(scene, entry)) {
                if (survivingOut != null) survivingOut.add(entry);
                continue;
            }
            if (scene.tryRemoveViewer(entry.playerId())) {
                tracker.unrecordVisibleScene(entry.playerId(), scene);
                if (removed == null) removed = new ArrayList<>(4);
                removed.add(entry);
            }
        }
        if (removed != null && !removed.isEmpty()) {
            delivery.broadcastSingle(removed, SceneMetadataCodec.buildRemovePacket(scene.rawEntityIds()), false);
        }
    }

    private boolean isViewerStillEligible(ManagedScene scene, ManagedScene.ViewerEntry entry) {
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
        List<ManagedScene.ViewerEntry> targets = new ArrayList<>(8);
        if (scene.world() instanceof CraftWorld) {
            NearbyPlayerQuery.forEachWithinRadius(scene.world(), scene.x(), scene.y(), scene.z(), radius,
                    player -> tryClaimViewer(scene, player.getUniqueId(), player, null, targets));
        } else {
            for (UUID pid : spatial.trackedPlayersInWorld(scene.worldId())) {
                Player player = spatial.playerOf(pid);
                if (player != null) {
                    tryClaimViewer(scene, pid, player, spatial.connectionOf(pid), targets);
                }
            }
        }
        if (!targets.isEmpty()) dispatchSpawnBatch(scene, targets);
    }

    private void tryClaimViewer(
            ManagedScene scene, UUID pid, Player player, @Nullable Connection hintedConn, List<ManagedScene.ViewerEntry> targets
    ) {
        if (scene.hasViewer(pid) || !spatial.hasSentChunk(pid, player, scene.worldId(), scene.chunkKey())) return;
        double px = spatial.resolveX(pid, player);
        double pz = spatial.resolveZ(pid, player);
        if (Double.isNaN(px) || Double.isNaN(pz) || !scene.canSeeAt(player, px, pz)) return;
        if (delivery.isReady(player, hintedConn) && scene.tryAddViewer(pid, player, hintedConn)) {
            tracker.recordVisibleScene(pid, scene);
            targets.add(new ManagedScene.ViewerEntry(pid, player, hintedConn));
        }
    }

    private void dispatchSpawnBatch(ManagedScene scene, List<ManagedScene.ViewerEntry> targets) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(scene.nodeCount() * 3);
        scene.appendSpawnPackets(batch);
        boolean localized = scene.isAnyLocalized();
        delivery.runInFrame(() -> delivery.broadcastBundle(targets, batch, localized));
    }
}

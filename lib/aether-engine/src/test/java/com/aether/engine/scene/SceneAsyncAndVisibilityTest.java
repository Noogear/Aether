package com.aether.engine.scene;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.SpatialProbe;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.server.Bootstrap;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies lock-free virtual entity ID allocation, off-main-thread sharded scene driving,
 * {@link PlayerSpatialService#forEachTrackedInRadius} chunk indexing, viewer sync deadband + topology
 * short-circuiting, per-node {@link SceneHandle#setNodeVisible(int, boolean)} semantics, and
 * {@link SpatialProbe#testMask27} bit indexing.
 */
final class SceneAsyncAndVisibilityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void defaultEntityIdsStayInLockFreePositiveBandAndDriveOffMainShard() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID ownerId = UUID.randomUUID();
        UUID farId = UUID.randomUUID();
        Player owner = stubPlayer(ownerId, world);
        Player far = stubPlayer(farId, world);
        RecordingDelivery delivery = new RecordingDelivery();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, null)) {
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();

            long topo0 = spatial.topologyVersion();
            obs.onPlayerChunkSent(ownerId, owner, null, worldId, 0, 0);
            obs.onPlayerPose(ownerId, owner, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            obs.onPlayerChunkSent(farId, far, null, worldId, 10, 10);
            obs.onPlayerPose(farId, far, null, worldId, 168.0, 64.0, 168.0, 0.0F, 0.0F, true, true, true);
            long topo1 = spatial.topologyVersion();
            assertTrue(topo1 > topo0, "Entering chunks must bump topologyVersion");

            // Same-chunk pose updates keep topologyVersion unchanged
            obs.onPlayerPose(ownerId, owner, null, worldId, 9.0, 64.0, 9.0, 45.0F, 10.0F, true, true, false);
            assertEquals(topo1, spatial.topologyVersion());

            // Chunk radius index visits only nearby tracked player without scanning far chunks
            Set<UUID> found = new HashSet<>();
            spatial.forEachTrackedInRadius(worldId, 8.0, 8.0, 32.0D, found::add);
            assertEquals(Set.of(ownerId), found);

            // Spawn and drive on off-main ShardedEventLoop via registerTick
            AtomicReference<SceneHandle> handleRef = new AtomicReference<>();
            CountDownLatch spawned = new CountDownLatch(1);
            loops.executeFor(ownerId, () -> {
                SceneSpec.MobNode mob = SceneSpec.MobNode.simple(EntityType.FOX, null);
                SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(mob),
                        SceneOptions.DEFAULT.withViewRadius(32.0D));
                handleRef.set(handle);
                spawned.countDown();
            });
            assertTrue(spawned.await(2, TimeUnit.SECONDS));
            SceneHandle handle = handleRef.get();
            int id = handle.entityIds()[0];
            assertTrue(id >= SceneEngine.VIRTUAL_ID_MIN && id <= 0x3FFF_FFFF,
                    "Default entity ID must stay in lock-free positive band: " + id);
            assertEquals(1, handle.viewerCount());

            // Micro hover-bob (<2 blocks, same topologyVersion) short-circuits viewer sync and emits only Pos packets
            delivery.clear();
            CountDownLatch moved = new CountDownLatch(3);
            AtomicInteger step = new AtomicInteger();
            Registration tick = loops.registerTick(ownerId, 1, () -> {
                int s = step.incrementAndGet();
                if (s <= 3) {
                    handle.move(8.0, 64.0 + s * 0.1, 8.0, 0.0F, 0.0F, 0.0F);
                    moved.countDown();
                }
            });
            assertTrue(moved.await(2, TimeUnit.SECONDS));
            tick.close();

            List<Packet<?>> movePkts = delivery.packetsFor(ownerId);
            assertEquals(3, movePkts.size());
            for (Packet<?> pkt : movePkts) assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, pkt);

            // Moving far player across chunks bumps topologyVersion and makes them discoverable on radius query
            obs.onPlayerPose(farId, far, null, worldId, 12.0, 64.0, 12.0, 0.0F, 0.0F, true, true, false);
            assertTrue(spatial.topologyVersion() > topo1);
            found.clear();
            spatial.forEachTrackedInRadius(worldId, 8.0, 8.0, 32.0D, found::add);
            assertEquals(Set.of(ownerId, farId), found);

            handle.close();
        }
    }

    @Test
    void setNodeVisibleTogglesSpawnMountsUpdatesAndInteractionRoutesAtomically() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID viewerAId = UUID.randomUUID();
        UUID viewerBId = UUID.randomUUID();
        Player viewerA = stubPlayer(viewerAId, world);
        Player viewerB = stubPlayer(viewerBId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(50_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            obs.onPlayerChunkSent(viewerAId, viewerA, null, worldId, 0, 0);
            obs.onPlayerPose(viewerAId, viewerA, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);

            SceneSpec.MobNode mob = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneSpec.TextNode tagV1 = SceneSpec.TextNode.simple(Component.text("Tag-v1"));
            SceneSpec.HitboxNode box = new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, 0.9F, 0.9F, true, ev -> {});
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(mob, tagV1, box),
                    SceneOptions.DEFAULT.withViewRadius(48.0D));
            int[] ids = handle.entityIds();
            handle.mountNodes(0, 1);

            assertTrue(handle.isNodeVisible(0) && handle.isNodeVisible(1) && handle.isNodeVisible(2));
            assertEquals(1, ingress.registeredRouteCount());
            assertThrows(IndexOutOfBoundsException.class, () -> handle.setNodeVisible(3, false));

            // Hide mounted nametag [1] and interactive hitbox [2]
            delivery.clear();
            handle.setNodeVisible(1, false);
            handle.setNodeVisible(1, false); // idempotent -> 0 packets
            handle.setNodeVisible(2, false);
            assertFalse(handle.isNodeVisible(1));
            assertFalse(handle.isNodeVisible(2));
            assertEquals(0, ingress.registeredRouteCount(), "Hiding interactive hitbox must unregister ingress route");

            List<Packet<?>> hidePkts = delivery.packetsFor(viewerAId);
            assertEquals(2, hidePkts.size());
            assertInstanceOf(ClientboundRemoveEntitiesPacket.class, hidePkts.get(0));
            assertInstanceOf(ClientboundRemoveEntitiesPacket.class, hidePkts.get(1));

            // Mutations while hidden update internal state silently (0 packets emitted)
            delivery.clear();
            handle.updateNode(1, SceneSpec.TextNode.simple(Component.text("Tag-v2")));
            handle.triggerAction(1, SceneAction.hurt());
            handle.moveNode(2, 12.0, 65.5, 12.0);
            assertTrue(delivery.packetsFor(viewerAId).isEmpty(), "Hidden node mutations must emit 0 packets");

            // Late-joining viewer B receives ONLY visible node [0] and NO stale mount packets
            delivery.clear();
            obs.onPlayerChunkSent(viewerBId, viewerB, null, worldId, 0, 0);
            obs.onPlayerPose(viewerBId, viewerB, null, worldId, 10.0, 64.0, 10.0, 0.0F, 0.0F, true, true, true);
            drainShards(loops, viewerBId);
            List<Packet<?>> bSpawn = delivery.packetsFor(viewerBId);
            assertTrue(bSpawn.stream().anyMatch(p -> p instanceof ClientboundAddEntityPacket add && add.getId() == ids[0]));
            assertTrue(bSpawn.stream().noneMatch(p -> p instanceof ClientboundAddEntityPacket add && add.getId() != ids[0]));
            assertTrue(bSpawn.stream().noneMatch(p -> p instanceof ClientboundSetPassengersPacket));

            // Re-show mounted nametag [1]: spawns with latest state + atomically restores SetPassengers onto [0]
            delivery.clear();
            handle.setNodeVisible(1, true);
            List<Packet<?>> showTag = delivery.packetsFor(viewerAId);
            assertTrue(showTag.stream().anyMatch(p -> p instanceof ClientboundAddEntityPacket add && add.getId() == ids[1]));
            assertTrue(showTag.stream().anyMatch(p -> p instanceof ClientboundSetEntityDataPacket));
            ClientboundSetPassengersPacket remount = showTag.stream()
                    .filter(ClientboundSetPassengersPacket.class::isInstance)
                    .map(ClientboundSetPassengersPacket.class::cast)
                    .findFirst().orElseThrow();
            assertEquals(ids[0], remount.getVehicle());
            assertArrayEquals(new int[]{ids[1]}, remount.getPassengers());

            // Re-show detached hitbox [2]: restores ingress route and spawns at updated independent position (12, 65.5, 12)
            delivery.clear();
            handle.setNodeVisible(2, true);
            assertEquals(1, ingress.registeredRouteCount());
            ClientboundAddEntityPacket boxSpawn = delivery.packetsFor(viewerAId).stream()
                    .filter(ClientboundAddEntityPacket.class::isInstance)
                    .map(ClientboundAddEntityPacket.class::cast)
                    .findFirst().orElseThrow();
            assertEquals(ids[2], boxSpawn.getId());
            assertEquals(12.0D, boxSpawn.getX(), 1e-6D);
            assertEquals(65.5D, boxSpawn.getY(), 1e-6D);
            assertEquals(12.0D, boxSpawn.getZ(), 1e-6D);

            // Hide vehicle [0] then show vehicle [0]: restores SetPassengers for its visible passenger [1]
            handle.setNodeVisible(0, false);
            delivery.clear();
            handle.setNodeVisible(0, true);
            ClientboundSetPassengersPacket vehicleRemount = delivery.packetsFor(viewerAId).stream()
                    .filter(ClientboundSetPassengersPacket.class::isInstance)
                    .map(ClientboundSetPassengersPacket.class::cast)
                    .findFirst().orElseThrow();
            assertEquals(ids[0], vehicleRemount.getVehicle());
            assertArrayEquals(new int[]{ids[1]}, vehicleRemount.getPassengers());

            handle.close();
        }
    }

    @Test
    void spatialProbeTestMask27MapsAll27CellsUniquelyAndAllowsOutOfRange() {
        int cx = 100, cy = 64, cz = -20;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int bit = (dy + 1) * 9 + (dz + 1) * 3 + (dx + 1);
                    int singleBitMask = 1 << bit;
                    assertTrue(SpatialProbe.testMask27(cx, cy, cz, singleBitMask, cx + dx, cy + dy, cz + dz));
                    assertFalse(SpatialProbe.testMask27(cx, cy, cz, SpatialProbe.ALL_PASSABLE_MASK_27 ^ singleBitMask,
                            cx + dx, cy + dy, cz + dz));
                }
            }
        }
        // Out-of-cube coordinates safely return true even when mask is 0
        assertTrue(SpatialProbe.testMask27(cx, cy, cz, 0, cx + 2, cy, cz));
        assertTrue(SpatialProbe.testMask27(cx, cy, cz, 0, cx, cy - 2, cz));
        assertTrue(SpatialProbe.testMask27(cx, cy, cz, 0, cx, cy, cz + 5));
        assertFalse(SpatialProbe.testMask27(cx, cy, cz, 0, cx, cy, cz));
    }

    @Test
    void staleDetachCannotRemoveNewViewerWithSameId() {
        UUID id = UUID.randomUUID();
        World world = stubWorld(UUID.randomUUID());
        var viewers = new SceneViewerState(32);
        var alive = new java.util.concurrent.atomic.AtomicBoolean(true);
        Object ready = new Object();
        var first = viewers.tryAdd(alive, id, stubPlayer(id, world), ready, true);
        assertTrue(viewers.remove(id, first));
        var next = viewers.tryAdd(alive, id, stubPlayer(id, world), ready, true);
        assertFalse(viewers.remove(id, first));
        assertTrue(viewers.remove(id, next));
    }

    @Test
    void unpinnedSceneResynchronizesWhenMutatedWhileSpawning() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        AtomicInteger idSeq = new AtomicInteger(65_000);
        AtomicInteger sendBundles = new AtomicInteger();
        AtomicReference<SceneHandle> handleRef = new AtomicReference<>();
        RecordingDelivery delivery = new RecordingDelivery() {
            @Override
            void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> batch) {
                super.sendBundle(player, readyConn, batch);
                if (sendBundles.incrementAndGet() == 1) {
                    SceneHandle h = handleRef.get();
                    if (h != null) h.updateNode(0, SceneSpec.TextNode.simple(Component.text("Updated-v2")));
                }
            }
        };

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            UUID viewerId = UUID.randomUUID();
            Player viewer = stubPlayer(viewerId, world);
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();

            SceneHandle handle = engine.spawn(
                    world, 8.0, 64.0, 8.0, 0.0F, 0.0F,
                    List.of(SceneSpec.TextNode.simple(Component.text("Initial-v1"))),
                    SceneOptions.DEFAULT.withViewRadius(32.0D)
            );
            handleRef.set(handle);

            obs.onPlayerPose(viewerId, viewer, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            obs.onPlayerChunkSent(viewerId, viewer, null, worldId, 0, 0);
            drainShards(loops, viewerId);

            assertEquals(1, handle.viewerCount());
            assertEquals(2, sendBundles.get(),
                    "An unpinned spawn must replay concurrent changes before publication");
            long metaPackets = delivery.packetsFor(viewerId).stream()
                    .filter(ClientboundSetEntityDataPacket.class::isInstance)
                    .count();
            assertEquals(2L, metaPackets);

            handle.close();
        }
    }

    @Test
    void shardPinnedSceneSerializesCrossShardViewerClaimsAndExternalRefreshWithoutOutOfOrderMoves() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(60_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 4, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            UUID ownerId = UUID.randomUUID();
            var ownerShard = loops.shardFor(ownerId);
            // Pick a viewer guaranteed to hash to a DIFFERENT shard than ownerId
            UUID viewerId = UUID.randomUUID();
            while (loops.shardFor(viewerId) == ownerShard) viewerId = UUID.randomUUID();
            Player viewer = stubPlayer(viewerId, world);
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();

            // Spawn scene on ownerShard -> automatically pinned to ownerShard
            AtomicReference<SceneHandle> handleRef = new AtomicReference<>();
            CountDownLatch spawned = new CountDownLatch(1);
            loops.executeFor(ownerId, () -> {
                SceneSpec.MobNode mob = SceneSpec.MobNode.simple(EntityType.FOX, null);
                handleRef.set(engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(mob),
                        SceneOptions.DEFAULT.withViewRadius(32.0D)));
                spawned.countDown();
            });
            assertTrue(spawned.await(2, TimeUnit.SECONDS));
            SceneHandle handle = handleRef.get();

            // Drive rapid ownerShard moves while viewer on another shard enters & triggers external refreshVisibility
            CountDownLatch doneMoves = new CountDownLatch(1);
            loops.executeFor(ownerId, () -> {
                for (int i = 1; i <= 25; i++) {
                    handle.move(8.0 + i * 0.05, 64.0, 8.0, i * 2.0F, 0.0F, i * 2.0F);
                }
                doneMoves.countDown();
            });
            obs.onPlayerChunkSent(viewerId, viewer, null, worldId, 0, 0);
            obs.onPlayerPose(viewerId, viewer, null, worldId, 9.0, 64.0, 9.0, 0.0F, 0.0F, true, true, true);
            // Calling refreshVisibility from non-shard thread routes safely onto ownerShard
            handle.refreshVisibility();

            assertTrue(doneMoves.await(3, TimeUnit.SECONDS));
            drainShards(loops, viewerId, ownerId);
            drainShards(loops, ownerId);

            List<Packet<?>> viewerPkts = delivery.packetsFor(viewerId);
            assertFalse(viewerPkts.isEmpty(), "Cross-shard viewer must receive spawn packets");
            assertInstanceOf(ClientboundAddEntityPacket.class, viewerPkts.get(0),
                    "First packet for cross-shard viewer must ALWAYS be AddEntity, never MoveEntity");

            // Hold the owner until both viewer scans have run. The old eviction must recheck the new position.
            var release = new java.util.concurrent.CompletableFuture<Void>();
            ownerShard.execute(() -> release.orTimeout(5, TimeUnit.SECONDS).join());
            try {
                obs.onPlayerPose(viewerId, viewer, null, worldId, 200.0, 64.0, 200.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, viewerId);
                obs.onPlayerPose(viewerId, viewer, null, worldId, 9.0, 64.0, 9.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, viewerId);
            } finally {
                release.complete(null);
            }
            drainShards(loops, ownerId);
            assertEquals(1, handle.viewerCount());

            var resend = new java.util.concurrent.CompletableFuture<Void>();
            ownerShard.execute(() -> resend.orTimeout(5, TimeUnit.SECONDS).join());
            try {
                obs.onPlayerChunkForgotten(viewerId, viewer, null, worldId, 0, 0);
                drainShards(loops, viewerId);
                obs.onPlayerChunkSent(viewerId, viewer, null, worldId, 0, 0);
                drainShards(loops, viewerId);
            } finally {
                resend.complete(null);
            }
            drainShards(loops, ownerId);
            assertEquals(1, handle.viewerCount(), "Resent chunk must reclaim a stationary viewer");

            // Viewer moves far out of range -> eviction routes cleanly to ownerShard and removes viewer
            obs.onPlayerPose(viewerId, viewer, null, worldId, 200.0, 64.0, 200.0, 0.0F, 0.0F, true, true, true);
            drainShards(loops, viewerId, ownerId);
            drainShards(loops, ownerId);
            assertEquals(0, handle.viewerCount());
            assertTrue(delivery.packetsFor(viewerId).stream().anyMatch(ClientboundRemoveEntitiesPacket.class::isInstance));

            handle.close();
        }
    }

    private static void drainShards(ShardedEventLoopGroup loops, UUID... playerIds) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(playerIds.length);
        for (UUID pid : playerIds) loops.executeFor(pid, latch::countDown);
        assertTrue(latch.await(3, TimeUnit.SECONDS));
    }

    private static World stubWorld(UUID uid) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> "test_world";
                    case "getViewDistance" -> 6;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Player stubPlayer(UUID uid, World world) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "isOnline" -> true;
                    case "getWorld" -> world;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static class RecordingDelivery extends SceneDelivery {
        private static final Object READY = new Object();
        record Event(UUID playerId, Packet<?> packet) {}

        final List<Event> events = new CopyOnWriteArrayList<>();

        void clear() { events.clear(); }

        List<Packet<?>> packetsFor(UUID playerId) {
            List<Packet<?>> out = new ArrayList<>();
            for (Event e : events) if (e.playerId.equals(playerId)) out.add(e.packet);
            return out;
        }

        @Override @Nullable Object resolveReady(Player player, @Nullable Connection hinted) { return READY; }
        @Override void sendSingle(Player player, Object readyConn, Packet<?> packet) { events.add(new Event(player.getUniqueId(), packet)); }
        @Override void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> batch) {
            for (Packet<?> p : batch) events.add(new Event(player.getUniqueId(), p));
        }
        @Override void broadcastSingle(Collection<SceneViewerState.ViewerEntry> viewers, Packet<? super ClientGamePacketListener> packet, boolean localized) {
            for (SceneViewerState.ViewerEntry v : viewers) if (v.isReady()) events.add(new Event(v.playerId(), packet));
        }
        @Override void broadcastBundle(Collection<SceneViewerState.ViewerEntry> viewers, List<Packet<? super ClientGamePacketListener>> batch, boolean localized) {
            for (SceneViewerState.ViewerEntry v : viewers) {
                if (!v.isReady()) continue;
                for (Packet<?> p : batch) events.add(new Event(v.playerId(), p));
            }
        }
        @Override void runInFrame(Runnable work) { work.run(); }
    }

    @Test
    void stoppedShardReleasesItsScenesAndRejectsNewOwners() throws Exception {
        var world = stubWorld(UUID.randomUUID());
        var ids = new AtomicInteger(75_000);
        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> { throw new AssertionError(ex); });
             var ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             var spatial = new PlayerSpatialService(ingress);
             var engine = new SceneEngine(new RecordingDelivery(), ingress, spatial, null, w -> ids.incrementAndGet())) {
            var owner = UUID.randomUUID();
            var shard = loops.shardFor(owner);
            var spec = SceneSpec.TextNode.simple(Component.text("owned"));
            var options = SceneOptions.DEFAULT.withOwner(owner);
            var pinned = engine.spawn(world, 0, 64, 0, 0, 0, List.of(spec), options);
            var unpinned = engine.spawn(world, 0, 64, 0, spec);
            shard.close();
            shard.termination().get(3, TimeUnit.SECONDS);
            assertFalse(pinned.isAlive());
            assertTrue(unpinned.isAlive());
            assertEquals(1, engine.activeSceneCount());
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> engine.spawn(world, 0, 64, 0, 0, 0, List.of(spec), options));
            assertEquals(1, engine.activeSceneCount());
        }
    }
}

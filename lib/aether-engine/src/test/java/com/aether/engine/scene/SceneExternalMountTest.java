package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link SceneEngine#spawn} initial visibility filter (preventing first-frame
 * spawn/remove flashes) and {@link SceneHandle#mountOnExternalEntity} lifecycle, rotation-only
 * updates, late-join ordering, node visibility toggling, unmount snap-back, and close cleanup.
 */
final class SceneExternalMountTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void initialVisibilityFilterEliminatesFirstFrameFlashForFilteredViewers() {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID allowedId = UUID.randomUUID();
        UUID hiddenId = UUID.randomUUID();
        Player allowed = stubPlayer(allowedId, world);
        Player hidden = stubPlayer(hiddenId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(70_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("init-vis-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();

            // Both players already stand inside chunk (0, 0) BEFORE scene spawns
            obs.onPlayerChunkSent(allowedId, allowed, null, worldId, 0, 0);
            obs.onPlayerPose(allowedId, allowed, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            obs.onPlayerChunkSent(hiddenId, hidden, null, worldId, 0, 0);
            obs.onPlayerPose(hiddenId, hidden, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);

            SceneSpec.MobNode mob = SceneSpec.MobNode.simple(EntityType.ALLAY, null);
            SceneHandle handle = engine.spawn(
                    world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(mob),
                    SceneOptions.DEFAULT.withViewRadius(32.0D)
                            .withVisibilityFilter(p -> p.getUniqueId().equals(allowedId))
            );
            assertEquals(1, handle.viewerCount());
            assertTrue(delivery.packetsFor(hiddenId).isEmpty(), "Filtered viewer must receive 0 packets on spawn");
            assertFalse(delivery.packetsFor(allowedId).isEmpty());
            assertInstanceOf(ClientboundAddEntityPacket.class, delivery.packetsFor(allowedId).get(0));

            handle.close();
        }
    }

    @Test
    void externalEntityMountSkipsPositionMovesPreservesRotationReplaysOnLateJoinAndCleansUp() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID ownerId = UUID.randomUUID();
        UUID lateId = UUID.randomUUID();
        Player owner = stubPlayer(ownerId, world);
        Player late = stubPlayer(lateId, world);
        int ownerEntityId = 777;
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(75_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("ext-scene-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            obs.onPlayerChunkSent(ownerId, owner, null, worldId, 0, 0);
            obs.onPlayerPose(ownerId, owner, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);

            SceneSpec.MobNode pet = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneSpec.TextNode tag = SceneSpec.TextNode.simple(Component.text("Perch"));
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(pet, tag),
                    SceneOptions.DEFAULT.withViewRadius(48.0D));
            int[] ids = handle.entityIds();
            handle.mountNodes(0, 1);

            assertEquals(-1, handle.externalVehicleEntityId());
            assertThrows(IllegalArgumentException.class, () -> handle.mountOnExternalEntity(-1, 0));
            assertThrows(IllegalArgumentException.class, () -> handle.mountOnExternalEntity(ownerEntityId));

            // Mount pet node [0] onto external player entity 777
            delivery.clear();
            handle.mountOnExternalEntity(ownerEntityId, 0);
            assertEquals(ownerEntityId, handle.externalVehicleEntityId());
            assertThrows(IllegalStateException.class, () -> handle.moveNode(0, 9.0, 65.0, 9.0));

            ClientboundSetPassengersPacket mountPkt = assertInstanceOf(
                    ClientboundSetPassengersPacket.class, delivery.packetsFor(ownerId).get(0)
            );
            assertEquals(ownerEntityId, mountPkt.getVehicle());
            assertArrayEquals(new int[]{ids[0]}, mountPkt.getPassengers());

            // Position-only anchor move updates tracking silently (0 position packets for mounted pet & nametag)
            delivery.clear();
            handle.move(9.5, 65.0, 9.5, 0.0F, 0.0F, 0.0F);
            assertTrue(delivery.packetsFor(ownerId).isEmpty());

            // Rotation-only or pos+rot anchor move emits ONLY Rot + RotateHead (no Pos/Teleport!)
            delivery.clear();
            handle.move(10.0, 65.0, 10.0, 90.0F, 12.0F, 120.0F);
            List<Packet<?>> rotPkts = delivery.packetsFor(ownerId);
            assertEquals(2, rotPkts.size());
            assertInstanceOf(ClientboundMoveEntityPacket.Rot.class, rotPkts.get(0));
            assertInstanceOf(ClientboundRotateHeadPacket.class, rotPkts.get(1));

            // Late-joining viewer receives AddEntity(pet, tag) -> SetPassengers(pet->tag) -> SetPassengers(owner->pet)
            delivery.clear();
            obs.onPlayerChunkSent(lateId, late, null, worldId, 0, 0);
            obs.onPlayerPose(lateId, late, null, worldId, 11.0, 65.0, 11.0, 0.0F, 0.0F, true, true, true);
            drainShards(loops, lateId);
            List<Packet<?>> lateSpawn = delivery.packetsFor(lateId);
            List<ClientboundSetPassengersPacket> lateMounts = lateSpawn.stream()
                    .filter(ClientboundSetPassengersPacket.class::isInstance)
                    .map(ClientboundSetPassengersPacket.class::cast)
                    .toList();
            assertEquals(2, lateMounts.size());
            assertEquals(ids[0], lateMounts.get(0).getVehicle());
            assertEquals(ownerEntityId, lateMounts.get(1).getVehicle());
            assertArrayEquals(new int[]{ids[0]}, lateMounts.get(1).getPassengers());

            // Hiding and re-showing mounted node [0] removes entity and then atomically remounts onto ownerEntityId
            delivery.clear();
            handle.setNodeVisible(0, false);
            assertInstanceOf(ClientboundRemoveEntitiesPacket.class, delivery.packetsFor(ownerId).get(0));
            delivery.clear();
            handle.setNodeVisible(0, true);
            List<ClientboundSetPassengersPacket> reshowMounts = delivery.packetsFor(ownerId).stream()
                    .filter(ClientboundSetPassengersPacket.class::isInstance)
                    .map(ClientboundSetPassengersPacket.class::cast)
                    .toList();
            assertEquals(2, reshowMounts.size());
            assertEquals(ownerEntityId, reshowMounts.get(1).getVehicle());

            // Unmount restores owner's real passengers, clears binding, and teleports pet back to anchor
            delivery.clear();
            handle.unmountFromExternalEntity();
            assertEquals(-1, handle.externalVehicleEntityId());
            List<Packet<?>> unmountPkts = delivery.packetsFor(ownerId);
            ClientboundSetPassengersPacket restorePkt = assertInstanceOf(ClientboundSetPassengersPacket.class, unmountPkts.get(0));
            assertEquals(ownerEntityId, restorePkt.getVehicle());
            assertEquals(0, restorePkt.getPassengers().length);
            assertTrue(unmountPkts.stream().anyMatch(ClientboundTeleportEntityPacket.class::isInstance));

            // Re-mount then close scene -> binding must be cleaned up automatically
            handle.mountOnExternalEntity(ownerEntityId, 0);
            assertEquals(ownerEntityId, handle.externalVehicleEntityId());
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

    private static final class RecordingDelivery extends SceneDelivery {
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
            for (SceneViewerState.ViewerEntry v : viewers) events.add(new Event(v.playerId(), packet));
        }
        @Override void broadcastBundle(Collection<SceneViewerState.ViewerEntry> viewers, List<Packet<? super ClientGamePacketListener>> batch, boolean localized) {
            for (SceneViewerState.ViewerEntry v : viewers) for (Packet<?> p : batch) events.add(new Event(v.playerId(), p));
        }
        @Override void runInFrame(Runnable work) { work.run(); }
    }
}

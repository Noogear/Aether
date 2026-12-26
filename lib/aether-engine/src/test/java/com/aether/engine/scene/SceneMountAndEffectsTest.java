package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Display;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies persistent passenger mounts (late-join replay order, idempotency, cycle guards, move skipping),
 * independent detached node movement (hitbox decoupling, quantized zero-delta suppression, late-join spawn pos),
 * viewer-filtered particle/sound emission, and full {@link SceneSpec.TextStyle} encoding/diffing.
 */
final class SceneMountAndEffectsTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void textStyleEncodesAndDiffsOpacityDefaultBackgroundAndAlignmentBitsAccurately() {
        SceneSpec.TextStyle defaultStyle = SceneSpec.TextStyle.DEFAULT;
        SceneSpec.TextNode base = new SceneSpec.TextNode(Component.text("Tag"), SceneSpec.DisplayTransform.DEFAULT_CENTER, defaultStyle);

        // Default opacity (-1) omitted at spawn to save bandwidth
        ClientboundSetEntityDataPacket initMeta = SceneMetadataCodec.buildMetadataPacket(4001, base);
        assertNull(findDataValue(initMeta, SceneMetadataCodec.ID_TEXT_OPACITY));
        assertEquals(Display.TextDisplay.FLAG_SHADOW, findDataValue(initMeta, SceneMetadataCodec.ID_TEXT_STYLE_FLAGS));

        // Changing opacity, defaultBackground, and alignment LEFT emits exact diff
        SceneSpec.TextStyle styled = defaultStyle
                .withTextOpacity((byte) 120)
                .withDefaultBackground(true)
                .withAlignment(TextDisplay.TextAlignment.LEFT);
        SceneSpec.TextNode leftNode = new SceneSpec.TextNode(Component.text("Tag"), SceneSpec.DisplayTransform.DEFAULT_CENTER, styled);
        ClientboundSetEntityDataPacket diff = SceneMetadataDiff.buildMetadataDiffPacket(4001, base, leftNode);
        assertNotNull(diff);
        assertEquals(2, diff.packedItems().size());
        assertEquals((byte) 120, findDataValue(diff, SceneMetadataCodec.ID_TEXT_OPACITY));
        byte expectedLeft = (byte) (Display.TextDisplay.FLAG_SHADOW
                | Display.TextDisplay.FLAG_USE_DEFAULT_BACKGROUND
                | Display.TextDisplay.FLAG_ALIGN_LEFT);
        assertEquals(expectedLeft, findDataValue(diff, SceneMetadataCodec.ID_TEXT_STYLE_FLAGS));

        // Alignment RIGHT + resetting opacity back to -1 emits both changes cleanly
        SceneSpec.TextNode rightNode = new SceneSpec.TextNode(
                Component.text("Tag"), SceneSpec.DisplayTransform.DEFAULT_CENTER,
                styled.withTextOpacity(SceneSpec.TextStyle.DEFAULT_OPACITY).withAlignment(TextDisplay.TextAlignment.RIGHT)
        );
        ClientboundSetEntityDataPacket rightDiff = SceneMetadataDiff.buildMetadataDiffPacket(4001, leftNode, rightNode);
        assertNotNull(rightDiff);
        assertEquals((byte) -1, findDataValue(rightDiff, SceneMetadataCodec.ID_TEXT_OPACITY));
        byte expectedRight = (byte) (Display.TextDisplay.FLAG_SHADOW
                | Display.TextDisplay.FLAG_USE_DEFAULT_BACKGROUND
                | Display.TextDisplay.FLAG_ALIGN_RIGHT);
        assertEquals(expectedRight, findDataValue(rightDiff, SceneMetadataCodec.ID_TEXT_STYLE_FLAGS));
    }

    @Test
    void persistentMountsDetachedHitboxAndViewerFilteredEffectsWorkEndToEnd() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID allowedId = UUID.randomUUID();
        UUID hiddenId = UUID.randomUUID();
        Player allowed = stubPlayer(allowedId, world);
        Player hidden = stubPlayer(hiddenId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(40_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();

            // 3-node pet composition: [0]=Mob, [1]=Mounted Nametag, [2]=Detached Hitbox
            SceneSpec.MobNode mob = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneSpec.TextNode tag = SceneSpec.TextNode.simple(Component.text("Kitsune"));
            SceneSpec.HitboxNode box = new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, 0.8F, 0.8F, true, null);
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(mob, tag, box),
                    SceneOptions.DEFAULT.withViewRadius(48.0D));
            int[] ids = handle.entityIds();

            // Persistent mount BEFORE viewers arrive; idempotent repeat emits nothing; cycle/self rejected
            handle.mountNodes(0, 1);
            handle.mountNodes(0, 1);
            assertThrows(IllegalArgumentException.class, () -> handle.mountNodes(0, 0));
            assertThrows(IllegalArgumentException.class, () -> handle.mountNodes(1, 0));
            assertThrows(IllegalStateException.class, () -> handle.moveNode(1, 8.0, 65.0, 8.0));

            // Detach hitbox at physics pos (8, 63.5, 8) BEFORE viewers arrive
            handle.moveNode(2, 8.0, 63.5, 8.0);

            // Visibility filter allows only 'allowed' player (simulating vanish/privacy)
            handle.setVisibilityFilter(p -> p.getUniqueId().equals(allowedId));

            // Both players enter chunk (0, 0) nearby; only 'allowed' spawns!
            delivery.clear();
            obs.onPlayerChunkSent(allowedId, allowed, null, worldId, 0, 0);
            obs.onPlayerPose(allowedId, allowed, null, worldId, 10.0, 64.0, 10.0, 0.0F, 0.0F, true, true, true);
            obs.onPlayerChunkSent(hiddenId, hidden, null, worldId, 0, 0);
            obs.onPlayerPose(hiddenId, hidden, null, worldId, 10.0, 64.0, 10.0, 0.0F, 0.0F, true, true, true);
            drainShards(loops, allowedId, hiddenId);

            assertEquals(1, handle.viewerCount());
            assertTrue(delivery.packetsFor(hiddenId).isEmpty());

            // Verify spawn packet ordering: ALL 3 AddEntity packets precede the persistent SetPassengers packet,
            // AND detached hitbox spawns at its independent physics Y=63.5!
            List<Packet<?>> spawnPkts = delivery.packetsFor(allowedId);
            int lastAddIdx = -1;
            int mountIdx = -1;
            double hitboxSpawnY = Double.NaN;
            for (int i = 0; i < spawnPkts.size(); i++) {
                Packet<?> p = spawnPkts.get(i);
                if (p instanceof ClientboundAddEntityPacket add) {
                    lastAddIdx = i;
                    if (add.getId() == ids[2]) hitboxSpawnY = add.getY();
                } else if (p instanceof ClientboundSetPassengersPacket pax) {
                    mountIdx = i;
                    assertEquals(ids[0], pax.getVehicle());
                    assertArrayEquals(new int[]{ids[1]}, pax.getPassengers());
                }
            }
            assertTrue(lastAddIdx >= 0 && mountIdx > lastAddIdx, "SetPassengers must follow all AddEntity packets");
            assertEquals(63.5D, hitboxSpawnY, 1e-6D);

            // Hover-bob anchor move: mounted nametag (1) & detached hitbox (2) are SKIPPED -> only 1 Pos packet for mob (0)!
            delivery.clear();
            handle.move(8.0, 64.25, 8.0, 0.0F, 0.0F, 0.0F);
            List<Packet<?>> movePkts = delivery.packetsFor(allowedId);
            assertEquals(1, movePkts.size());
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, movePkts.get(0));

            // Quantized duplicate moveNode emits 0 packets; real step emits 1 Pos; >8 blocks emits Teleport
            delivery.clear();
            handle.moveNode(2, 8.0, 63.5, 8.0);
            assertTrue(delivery.packetsFor(allowedId).isEmpty());
            handle.moveNode(2, 8.5, 63.5, 8.0);
            assertEquals(1, delivery.packetsFor(allowedId).size());
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, delivery.packetsFor(allowedId).get(0));
            delivery.clear();
            handle.moveNode(2, 20.0, 63.5, 8.0);
            assertInstanceOf(ClientboundTeleportEntityPacket.class, delivery.packetsFor(allowedId).get(0));

            // resetNodeToAnchor snaps hitbox back to anchor
            delivery.clear();
            handle.resetNodeToAnchor(2);
            ClientboundTeleportEntityPacket snapped = assertInstanceOf(
                    ClientboundTeleportEntityPacket.class, delivery.packetsFor(allowedId).get(0)
            );
            assertEquals(ids[2], snapped.id());
            assertEquals(64.25D, snapped.change().position().y, 1e-3D);

            // Viewer-filtered particles & sounds ONLY reach eligible viewers (never hidden/vanished observers!)
            delivery.clear();
            handle.emitParticle(ParticleFx.ParticleSpec.of(Particle.HEART), ParticleFx.BurstStyle.SINGLE);
            handle.emitSound(Sound.sound(Key.key("minecraft:entity.fox.ambient"), Sound.Source.NEUTRAL, 0.8F, 1.1F));
            handle.emitSound(Sound.sound(Key.key("aether:pet.custom_chirp"), Sound.Source.AMBIENT, 1.0F, 1.0F));
            assertTrue(delivery.packetsFor(hiddenId).isEmpty());
            List<Packet<?>> fxPkts = delivery.packetsFor(allowedId);
            assertEquals(3, fxPkts.size());
            assertInstanceOf(ClientboundLevelParticlesPacket.class, fxPkts.get(0));
            ClientboundSoundPacket s1 = assertInstanceOf(ClientboundSoundPacket.class, fxPkts.get(1));
            ClientboundSoundPacket s2 = assertInstanceOf(ClientboundSoundPacket.class, fxPkts.get(2));
            assertEquals(0.8F, s1.getVolume(), 1e-4F);
            assertEquals(1.1F, s1.getPitch(), 1e-4F);
            assertEquals("aether:pet.custom_chirp", s2.getSound().value().location().toString());

            // Unmount emits empty passenger list
            delivery.clear();
            handle.unmountNodes(0);
            ClientboundSetPassengersPacket unmounted = assertInstanceOf(
                    ClientboundSetPassengersPacket.class, delivery.packetsFor(allowedId).get(0)
            );
            assertEquals(0, unmounted.getPassengers().length);

            // refreshVisibility re-evaluates dynamically when filter state changes externally
            delivery.clear();
            handle.setVisibilityFilter(p -> true);
            handle.refreshVisibility();
            assertEquals(2, handle.viewerCount());

            handle.close();
        }
    }

    private static void drainShards(ShardedEventLoopGroup loops, UUID... playerIds) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(playerIds.length);
        for (UUID pid : playerIds) loops.executeFor(pid, latch::countDown);
        assertTrue(latch.await(3, TimeUnit.SECONDS));
    }

    private static @Nullable Object findDataValue(ClientboundSetEntityDataPacket packet, int id) {
        for (DataValue<?> entry : packet.packedItems()) if (entry.id() == id) return entry.value();
        return null;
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

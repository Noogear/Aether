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
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.server.Bootstrap;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies three-tier {@link SceneNodeMorpher} entity ID reuse, reduced packet counts versus
 * despawn/respawn replacement, and interaction route synchronization during {@link SceneHandle#morphNodes}.
 */
final class SceneNodeMorpherTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void plannerReusesExactKeyThenSameTypeThenSpawnsAndDespawns() {
        SceneSpec.TextNode tA = SceneSpec.TextNode.simple(Component.text("A"));
        SceneSpec tB = SceneSpec.TextNode.simple(Component.text("B"));
        SceneSpec mobPig = SceneSpec.MobNode.simple(EntityType.PIG, Component.text("Pig"));
        SceneSpec mobCow = SceneSpec.MobNode.simple(EntityType.COW, Component.text("Cow"));
        SceneSpec box = new SceneSpec.HitboxNode(new Vector3f(), 1.0F, 1.0F, true, null);

        AtomicInteger seq = new AtomicInteger(900);
        SceneNodeMorpher.MorphPlan plan = SceneNodeMorpher.plan(
                new SceneSpec[]{tA, tB, mobPig},
                new String[]{"title", null, "pet"},
                new int[]{101, 102, 103},
                new SceneSpec[]{tA.withText(Component.text("A2")), SceneSpec.TextNode.simple(Component.text("B2")), mobCow, box},
                new String[]{"title", "rekeyed", "cow", null},
                seq::incrementAndGet
        );

        assertEquals(1, plan.exactMatchCount());
        assertEquals(1, plan.sameTypeMatchCount());
        assertEquals(2, plan.spawnedCount());
        assertEquals(101, plan.nextEntityIds()[0]);
        assertEquals(102, plan.nextEntityIds()[1]);
        assertEquals(901, plan.nextEntityIds()[2]);
        assertEquals(902, plan.nextEntityIds()[3]);
        assertEquals(1, plan.despawnedEntityIds().length);
        assertEquals(103, plan.despawnedEntityIds()[0]);
    }

    @Test
    void morphNodesReusesIdsWithoutSpawnRemovePacketsAndSyncsRoutes() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID playerId = UUID.randomUUID();
        Player player = stubPlayer(playerId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(30_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("morph-test", 2, null, ex -> { throw new AssertionError(ex); });
             ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            SceneSpec.TextNode title = SceneSpec.TextNode.simple(Component.text("Old"));
            SceneSpec.HitboxNode box = new SceneSpec.HitboxNode(new Vector3f(), 1.0F, 1.0F, true, ev -> {});
            SceneHandle handle = engine.spawnGroup(world, 8, 64, 8, 0, 0, List.of(title, box), 32);
            int[] initialIds = handle.entityIds();
            assertEquals(1, ingress.registeredRouteCount());

            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            obs.onPlayerPosition(playerId, player, null, worldId, 8, 64, 8);
            obs.onPlayerChunkSent(playerId, player, null, worldId, 0, 0);
            drain(loops, playerId);
            assertEquals(1, handle.viewerCount());

            delivery.clear();
            handle.morphNodes(List.of(
                    title.withText(Component.text("New")),
                    new SceneSpec.HitboxNode(new Vector3f(), 2.0F, 1.5F, true, null)
            ));
            int[] afterIds = handle.entityIds();
            assertEquals(initialIds[0], afterIds[0]);
            assertEquals(initialIds[1], afterIds[1]);
            assertEquals(0, ingress.registeredRouteCount());
            assertTrue(delivery.packets.stream().noneMatch(p -> p instanceof ClientboundAddEntityPacket));
            assertTrue(delivery.packets.stream().noneMatch(p -> p instanceof ClientboundRemoveEntitiesPacket));
            assertEquals(2, delivery.packets.stream().filter(p -> p instanceof ClientboundSetEntityDataPacket).count());

            // Adding a mob node and dropping the hitbox sends one atomic bundle with remove + spawn
            delivery.clear();
            handle.morphKeyedNodes(List.of(
                    SceneNodeMorpher.KeyedSpec.of("title", title.withText(Component.text("Final"))),
                    SceneNodeMorpher.KeyedSpec.of("actor", SceneSpec.MobNode.simple(EntityType.ALLAY, null))
            ));
            assertEquals(2, handle.nodeCount());
            assertEquals(1, delivery.packets.stream().filter(p -> p instanceof ClientboundRemoveEntitiesPacket).count());
            assertEquals(1, delivery.packets.stream().filter(p -> p instanceof ClientboundAddEntityPacket).count());
            assertFalse(delivery.packets.isEmpty());

            handle.close();
        }
    }

    private static void drain(ShardedEventLoopGroup loops, UUID playerId) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        loops.executeFor(playerId, latch::countDown);
        assertTrue(latch.await(3, TimeUnit.SECONDS));
    }

    private static World stubWorld(UUID uid) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> "morph_world";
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
        final List<Packet<?>> packets = new CopyOnWriteArrayList<>();

        void clear() { packets.clear(); }
        @Override boolean isReady(Player player, @Nullable Connection hinted) { return true; }
        @Override void sendSingle(Player player, @Nullable Connection hinted, Packet<?> packet) { packets.add(packet); }
        @Override void sendBundle(Player player, @Nullable Connection hinted, List<Packet<? super ClientGamePacketListener>> batch) { packets.addAll(batch); }
        @Override void broadcastSingle(Collection<ManagedScene.ViewerEntry> viewers, Packet<? super ClientGamePacketListener> packet, boolean localized) { packets.add(packet); }
        @Override void broadcastBundle(Collection<ManagedScene.ViewerEntry> viewers, List<Packet<? super ClientGamePacketListener>> batch, boolean localized) { packets.addAll(batch); }
        @Override void runInFrame(Runnable work) { work.run(); }
    }
}

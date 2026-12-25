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
import net.minecraft.server.Bootstrap;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies 3D DDA ray occlusion accuracy, section bitmap caching/invalidation, and
 * {@link CullingPolicy} integration inside {@link SceneEngine}.
 */
final class SceneOcclusionCullingTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void pureDdaRayDetectsWallsSkipsEndpointsAndRespectsMaxSteps() {
        // Wall at x = 5 blocking sight from (0.5, 65.5, 0.5) to (10.5, 65.5, 0.5)
        assertTrue(SceneOcclusionCulling.isOccluded(
                0.5, 65.5, 0.5, 10.5, 65.5, 0.5, 32, (x, y, z) -> x == 5 && y == 65 && z == 0
        ));
        // Clear line of sight
        assertFalse(SceneOcclusionCulling.isOccluded(
                0.5, 65.5, 0.5, 10.5, 65.5, 0.5, 32, (x, y, z) -> false
        ));
        // Diagonal wall check
        assertTrue(SceneOcclusionCulling.isOccluded(
                0.5, 65.5, 0.5, 6.5, 65.5, 6.5, 32, (x, y, z) -> x == 3 && y == 65 && z == 3
        ));
        // Start and end cells never self-occlude
        assertFalse(SceneOcclusionCulling.isOccluded(
                0.5, 65.5, 0.5, 1.5, 65.5, 0.5, 8, (x, y, z) -> (x == 0 || x == 1) && y == 65 && z == 0
        ));
        // Bounded step limit stops before reaching distant wall
        assertFalse(SceneOcclusionCulling.isOccluded(
                0.5, 65.5, 0.5, 20.5, 65.5, 0.5, 3, (x, y, z) -> x == 10 && y == 65 && z == 0
        ));
    }

    @Test
    void cullingPoliciesDriveViewerVisibilityWithCachedSectionBitmaps() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID playerId = UUID.randomUUID();
        Player player = stubPlayer(playerId, world);
        AtomicInteger ids = new AtomicInteger(40_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("cull-test", 2, null, ex -> { throw new AssertionError(ex); });
             ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(new NoOpDelivery(), ingress, spatial, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            SceneHandle handle = engine.spawnGroup(world, 10.5, 65.62, 0.5, 0, 0,
                    List.of(SceneSpec.TextNode.simple(Component.text("Hidden"))), 16.0);
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            obs.onPlayerChunkSent(playerId, player, null, worldId, 0, 0);
            obs.onPlayerPosition(playerId, player, null, worldId, 0.5, 64.0, 0.5);
            drain(loops, playerId);
            assertEquals(1, handle.viewerCount());

            // Place solid block at (5, 65, 0) in section (0, 4, 0) and enable OCCLUSION_DDA
            long[] bits = new long[64];
            int idx = ((65 & 15) << 8) | ((0 & 15) << 4) | (5 & 15);
            bits[idx >>> 6] |= 1L << (idx & 63);
            engine.occlusionCulling().updateSectionBitmap(worldId, 0, 4, 0, bits);
            handle.setCullingPolicy(CullingPolicy.OCCLUSION_DDA);
            assertEquals(CullingPolicy.OCCLUSION_DDA, handle.cullingPolicy());
            assertEquals(0, handle.viewerCount());

            // Invalidating the section restores visibility conservatively
            engine.occlusionCulling().invalidateSection(worldId, 0, 4, 0);
            handle.refreshVisibility();
            assertEquals(1, handle.viewerCount());

            // Policy NONE skips distance culling so an already-attached viewer stays retained beyond view radius
            handle.setCullingPolicy(CullingPolicy.NONE);
            obs.onPlayerPosition(playerId, player, null, worldId, 120.0, 64.0, 0.5);
            drain(loops, playerId);
            assertEquals(1, handle.viewerCount());

            // Switching back to DISTANCE_ONLY evicts the out-of-range viewer immediately
            handle.setCullingPolicy(CullingPolicy.DISTANCE_ONLY);
            assertEquals(0, handle.viewerCount());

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
                    case "getName" -> "cull_world";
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

    private static final class NoOpDelivery extends SceneDelivery {
        @Override boolean isReady(Player player, @Nullable Connection hinted) { return true; }
        @Override void sendSingle(Player player, @Nullable Connection hinted, Packet<?> packet) {}
        @Override void sendBundle(Player player, @Nullable Connection hinted, List<Packet<? super ClientGamePacketListener>> batch) {}
        @Override void broadcastSingle(Collection<ManagedScene.ViewerEntry> viewers, Packet<? super ClientGamePacketListener> packet, boolean localized) {}
        @Override void broadcastBundle(Collection<ManagedScene.ViewerEntry> viewers, List<Packet<? super ClientGamePacketListener>> batch, boolean localized) {}
        @Override void runInFrame(Runnable work) { work.run(); }
    }
}

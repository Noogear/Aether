package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialListener;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Display;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.DyedItemColor;
import org.bukkit.World;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Paper 26.3 {@code Display} metadata ID anchors, differential metadata/equipment encoding,
 * zero-reflection {@link ClientboundRotateHeadPacket}, Netty-driven visibility reconciliation,
 * dynamic {@code move()} enter/leave diffing, per-viewer localization guard, and Folia concurrency.
 */
final class SceneEngineTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void metadataIdsMatchPaper263PublicAnchorsExactly() {
        assertEquals(Display.DATA_POS_ROT_INTERPOLATION_DURATION_ID.id(), SceneMetadataCodec.ID_DISPLAY_POS_ROT_DURATION);
        assertEquals(Display.TextDisplay.DATA_LINE_WIDTH_ID.id(), SceneMetadataCodec.ID_TEXT_LINE_WIDTH);
        assertEquals(Display.TextDisplay.DATA_BACKGROUND_COLOR_ID.id(), SceneMetadataCodec.ID_TEXT_BACKGROUND);
    }

    @Test
    void metadataCodecBuildsSpawnDiffEquipmentRotateHeadAndLocaleDetectionAccurately() {
        SceneSpec.TextNode text = SceneSpec.TextNode.simple(Component.text("Aether Hologram"));
        List<Packet<? super ClientGamePacketListener>> spawn = new ArrayList<>();
        UUID entityUuid = UUID.randomUUID();

        SceneMetadataCodec.appendSpawnPackets(5001, entityUuid, 10.5, 64.0, -20.25, 90.0F, 15.0F, text, spawn);
        assertEquals(2, spawn.size());
        ClientboundAddEntityPacket add = assertInstanceOf(ClientboundAddEntityPacket.class, spawn.get(0));
        assertEquals(5001, add.getId());
        assertEquals(entityUuid, add.getUUID());
        assertEquals(10.5, add.getX());
        assertEquals(64.0, add.getY());
        assertEquals(-20.25, add.getZ());

        // Differential metadata: text-only update emits ONLY ID_TEXT_VALUE and never resets interpolation
        ClientboundSetEntityDataPacket textDiff = SceneMetadataDiff.buildMetadataDiffPacket(
                5001, text, text.withText(Component.text("Updated Line"))
        );
        assertNotNull(textDiff);
        assertEquals(1, textDiff.packedItems().size());
        assertEquals(SceneMetadataCodec.ID_TEXT_VALUE, textDiff.packedItems().get(0).id());
        assertNull(SceneMetadataDiff.buildMetadataDiffPacket(5001, text, text));

        // Scale change emits ID_DISPLAY_INTERP_START + ID_DISPLAY_SCALE
        SceneSpec.TextNode scaled = new SceneSpec.TextNode(
                text.text(),
                text.transform().withScale(new Vector3f(2.0F, 2.0F, 2.0F)),
                text.style()
        );
        ClientboundSetEntityDataPacket scaleDiff = SceneMetadataDiff.buildMetadataDiffPacket(5001, text, scaled);
        assertNotNull(scaleDiff);
        assertEquals(2, scaleDiff.packedItems().size());
        assertEquals(SceneMetadataCodec.ID_DISPLAY_INTERP_START, scaleDiff.packedItems().get(0).id());
        assertEquals(SceneMetadataCodec.ID_DISPLAY_SCALE, scaleDiff.packedItems().get(1).id());

        // Zero-reflection ClientboundRotateHeadPacket via STREAM_CODEC
        ClientboundRotateHeadPacket head = SceneMetadataCodec.buildRotateHeadPacket(5001, 90.0F);
        assertEquals(90.0F, head.getYHeadRot(), 1.5F);

        // Equipment diff emits modified & cleared slots
        ItemStack sword = CraftItemStack.asBukkitMirror(
                new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY)
        );
        ItemStack pickaxe = CraftItemStack.asBukkitMirror(
                new net.minecraft.world.item.ItemStack(Holder.direct(Items.NETHERITE_PICKAXE), 1, DataComponentPatch.EMPTY)
        );
        ClientboundSetEquipmentPacket eqAdd = SceneMetadataDiff.buildEquipmentDiffPacket(
                5001, Map.of(), Map.of(EquipmentSlot.HAND, sword)
        );
        assertNotNull(eqAdd);
        assertEquals(1, eqAdd.getSlots().size());
        assertNull(SceneMetadataDiff.buildEquipmentDiffPacket(
                5001, Map.of(EquipmentSlot.HAND, sword), Map.of(EquipmentSlot.HAND, sword)
        ));
        ClientboundSetEquipmentPacket eqSwapAndClear = SceneMetadataDiff.buildEquipmentDiffPacket(
                5001, Map.of(EquipmentSlot.HAND, sword, EquipmentSlot.OFF_HAND, pickaxe),
                Map.of(EquipmentSlot.HAND, pickaxe)
        );
        assertNotNull(eqSwapAndClear);
        assertEquals(2, eqSwapAndClear.getSlots().size());

        // Visual strip removes private CUSTOM_DATA while preserving DYED_COLOR and glint
        net.minecraft.world.item.ItemStack rawLeather = new net.minecraft.world.item.ItemStack(
                Holder.direct(Items.LEATHER_CHESTPLATE), 1, DataComponentPatch.EMPTY
        );
        CompoundTag secretTag = new CompoundTag();
        secretTag.putString("aether_secret", "do_not_leak");
        rawLeather.set(DataComponents.CUSTOM_DATA, CustomData.of(secretTag));
        rawLeather.set(DataComponents.DYED_COLOR, new DyedItemColor(0xFF3366));
        rawLeather.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        net.minecraft.world.item.ItemStack stripped = SceneMetadataCodec.stripVisualItem(rawLeather);
        assertNull(stripped.get(DataComponents.CUSTOM_DATA));
        assertEquals(new DyedItemColor(0xFF3366), stripped.get(DataComponents.DYED_COLOR));
        assertEquals(Boolean.TRUE, stripped.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE));

        // Translatable component detection (including nested children)
        assertFalse(SceneMetadataCodec.requiresPerViewerLocale(text));
        assertTrue(SceneMetadataCodec.requiresPerViewerLocale(
                SceneSpec.TextNode.simple(Component.text("Prefix: ").append(Component.translatable("aether.gui.title")))
        ));

        ClientboundTeleportEntityPacket move = SceneMetadataCodec.buildMovePacket(
                5001, 12.0, 65.0, -18.0, 45.0F, 0.0F, new Vector3f(0.0F, 1.5F, 0.0F)
        );
        assertEquals(5001, move.id());
        assertEquals(66.5, move.change().position().y);

        ClientboundRemoveEntitiesPacket remove = new ClientboundRemoveEntitiesPacket(5001, 5002);
        assertEquals(List.of(5001, 5002), remove.entityIds());
    }

    @Test
    void nettyTrackingHandlesChunkSyncMoveEnterLeaveLocalizationAndEquipment() throws Exception {
        UUID worldId = UUID.randomUUID();
        World stubWorld = stubWorld(worldId);
        UUID playerAId = UUID.randomUUID();
        UUID playerBId = UUID.randomUUID();
        Player playerA = stubPlayer(playerAId, stubWorld);
        Player playerB = stubPlayer(playerBId, stubWorld);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(10_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("scene-flow", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            List<PlayerSpatialSnapshot> publicSnapshots = new CopyOnWriteArrayList<>();
            var listenerReg = spatial.addListener(new PlayerSpatialListener() {
                @Override
                public void onPositionChanged(PlayerSpatialSnapshot snap) {
                    publicSnapshots.add(snap);
                }
            });
            try (SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> ids.incrementAndGet())) {
                SceneSpec.TextNode title = SceneSpec.TextNode.simple(Component.text("Static Title"));
                SceneSpec.MobNode pet = SceneSpec.MobNode.simple(
                        EntityType.ALLAY, new Vector3f(0.0F, 0.0F, 0.0F),
                        Component.text("Buddy"), true, Map.of(), interaction -> {}
                );

                // Spawn with custom 80-block radius (larger than default 48)
                SceneHandle handle = engine.spawn(stubWorld, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(title, pet),
                        SceneOptions.DEFAULT.withViewRadius(80.0D));
                assertEquals(0, handle.viewerCount());
                assertEquals(1, ingress.registeredRouteCount());

                // 1. Player A positions nearby BEFORE chunk (0, 0) is sent -> must NOT spawn yet
                obs.onPlayerPose(playerAId, playerA, null, worldId, 10.0, 64.0, 10.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, playerAId, playerBId);
                assertEquals(0, handle.viewerCount());
                assertNotNull(spatial.snapshot(playerAId));
                assertEquals(10.0, spatial.snapshot(playerAId).x());
                assertFalse(publicSnapshots.isEmpty());

                // 2. Chunk (0, 0) sent to Player A -> atomic spawn bundle emitted (including Mob head rot)
                obs.onPlayerChunkSent(playerAId, playerA, null, worldId, 0, 0);
                drainShards(loops, playerAId, playerBId);
                assertTrue(spatial.hasLoadedChunk(playerAId, worldId, 0, 0));
                assertEquals(1, handle.viewerCount());
                assertTrue(delivery.hasEvent(playerAId, "send-bundle", ClientboundAddEntityPacket.class));
                assertTrue(delivery.hasEvent(playerAId, "send-bundle", ClientboundRotateHeadPacket.class));

                // 3. Updating node 0 with TranslatableComponent routes via localized broadcast (NOT pre-encoded)
                delivery.clear();
                handle.updateNode(0, title.withText(Component.translatable("aether.pet.name")));
                assertTrue(delivery.hasEvent(playerAId, "broadcast-single-localized", ClientboundSetEntityDataPacket.class));
                assertFalse(delivery.hasEvent(playerAId, "broadcast-single", ClientboundSetEntityDataPacket.class));

                // 4. Updating MobNode equipment emits ClientboundSetEquipmentPacket
                delivery.clear();
                ItemStack sword = CraftItemStack.asBukkitMirror(
                        new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY)
                );
                handle.updateNode(1, pet.withEquipment(Map.of(EquipmentSlot.HAND, sword)));
                assertTrue(delivery.hasEvent(playerAId, "broadcast-single", ClientboundSetEquipmentPacket.class));

                // 5. Player B enters chunk (12, 0) at x=200 (far from scene at x=8) -> not visible yet
                obs.onPlayerChunkSent(playerBId, playerB, null, worldId, 12, 0);
                obs.onPlayerPose(playerBId, playerB, null, worldId, 200.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, playerAId, playerBId);
                assertEquals(1, handle.viewerCount());

                // 6. Move scene from (8,64,8) -> (198,64,8): Player A evicted, Player B dynamically spawned (localized)!
                delivery.clear();
                handle.move(198.0, 64.0, 8.0, 120.0F, 0.0F);
                assertEquals(1, handle.viewerCount());
                assertTrue(delivery.hasEvent(playerAId, "broadcast-single", ClientboundRemoveEntitiesPacket.class));
                assertTrue(delivery.hasEvent(playerBId, "broadcast-bundle-localized", ClientboundAddEntityPacket.class));

                // 7. Small step (<8 blocks) uses compact relative PosRot + RotateHead; large jump (>8 blocks) uses Teleport
                delivery.clear();
                handle.move(199.0, 64.0, 8.0, 180.0F, 0.0F);
                assertTrue(delivery.hasEvent(playerBId, "broadcast-bundle", ClientboundMoveEntityPacket.PosRot.class));
                assertTrue(delivery.hasEvent(playerBId, "broadcast-bundle", ClientboundRotateHeadPacket.class));
                assertFalse(delivery.hasEvent(playerBId, "broadcast-bundle", ClientboundTeleportEntityPacket.class));

                obs.onPlayerChunkSent(playerBId, playerB, null, worldId, 13, 0);
                drainShards(loops, playerAId, playerBId);
                delivery.clear();
                handle.move(212.0, 64.0, 8.0, 90.0F, 0.0F);
                assertTrue(delivery.hasEvent(playerBId, "broadcast-bundle", ClientboundTeleportEntityPacket.class));
                assertTrue(delivery.hasEvent(playerBId, "broadcast-bundle", ClientboundRotateHeadPacket.class));

                // 8. Custom 80-block radius + 6-block exit hysteresis prevents boundary thrashing
                obs.onPlayerPose(playerBId, playerB, null, worldId, 130.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, playerAId, playerBId);
                handle.setVisibilityFilter(p -> true);
                assertEquals(1, handle.viewerCount());
                obs.onPlayerPose(playerBId, playerB, null, worldId, 120.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, playerAId, playerBId);
                assertEquals(0, handle.viewerCount());
                obs.onPlayerPose(playerBId, playerB, null, worldId, 130.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, playerAId, playerBId);
                assertEquals(0, handle.viewerCount());
                obs.onPlayerPose(playerBId, playerB, null, worldId, 140.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
                drainShards(loops, playerAId, playerBId);
                assertEquals(1, handle.viewerCount());

                // 9. Chunk forget detaches Player B and sends RemoveEntitiesPacket
                delivery.clear();
                obs.onPlayerChunkForgotten(playerBId, playerB, null, worldId, 13, 0);
                drainShards(loops, playerAId, playerBId);
                assertFalse(spatial.hasLoadedChunk(playerBId, worldId, 13, 0));
                assertEquals(0, handle.viewerCount());
                assertTrue(delivery.hasEvent(playerBId, "send-single", ClientboundRemoveEntitiesPacket.class));

                // 10. World reset detaches viewer WITHOUT sending redundant RemoveEntitiesPacket
                obs.onPlayerChunkSent(playerBId, playerB, null, worldId, 13, 0);
                drainShards(loops, playerAId, playerBId);
                assertEquals(1, handle.viewerCount());
                delivery.clear();
                obs.onPlayerWorldReset(playerBId, playerB, null, UUID.randomUUID());
                drainShards(loops, playerAId, playerBId);
                assertEquals(0, handle.viewerCount());
                assertTrue(delivery.events.isEmpty());

                // 11. Invalid updates fail fast and close detaches cleanly
                SceneSpec.HitboxNode box = new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, 1.0F, 1.0F, true, null);
                assertThrows(IllegalArgumentException.class, () -> handle.updateNode(0, box));
                assertThrows(IndexOutOfBoundsException.class, () -> handle.updateNode(5, title));

                listenerReg.close();
                handle.close();
                assertFalse(handle.isAlive());
                assertEquals(0, engine.activeSceneCount());
                assertEquals(0, ingress.registeredRouteCount());
            }
        }
    }

    @Test
    void concurrentFoliaStressTestHasZeroExceptionsAndZeroLeaks() throws Exception {
        UUID worldId = UUID.randomUUID();
        World stubWorld = stubWorld(worldId);
        List<UUID> playerIds = new ArrayList<>();
        List<Player> players = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            UUID pid = UUID.randomUUID();
            playerIds.add(pid);
            players.add(stubPlayer(pid, stubWorld));
        }
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(50_000);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("folia-stress", 4, null, ex -> failure.compareAndSet(null, ex));
             ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            try (SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> ids.incrementAndGet());
                 ExecutorService pool = Executors.newFixedThreadPool(8)) {

                CountDownLatch done = new CountDownLatch(8);
                for (int worker = 0; worker < 4; worker++) {
                    int w = worker;
                    pool.submit(() -> {
                        try {
                            for (int i = 0; i < 15; i++) {
                                SceneHandle h = engine.spawn(
                                        stubWorld, w * 16.0 + i, 64.0, i * 2.0, 0.0F, 0.0F,
                                        List.of(
                                                SceneSpec.TextNode.simple(Component.text("S-" + w + "-" + i)),
                                                new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, 1.0F, 1.0F, true, ev -> {})
                                        ),
                                        SceneOptions.DEFAULT.withViewRadius(48.0D)
                                );
                                h.move(w * 16.0 + i + 20.0, 65.0, i * 2.0 + 16.0, 90.0F, 0.0F);
                                h.updateNode(0, SceneSpec.TextNode.simple(Component.text("U-" + w + "-" + i)));
                                h.close();
                            }
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                for (int worker = 0; worker < 4; worker++) {
                    int w = worker;
                    pool.submit(() -> {
                        try {
                            for (int round = 0; round < 30; round++) {
                                int idx = (w * 4 + round) % playerIds.size();
                                UUID pid = playerIds.get(idx);
                                Player p = players.get(idx);
                                int cx = round % 5;
                                obs.onPlayerChunkSent(pid, p, null, worldId, cx, 0);
                                obs.onPlayerPose(pid, p, null, worldId, cx * 16.0 + 4.0, 64.0, 4.0, 0.0F, 0.0F, true, true, true);
                                if (round % 3 == 0) {
                                    obs.onPlayerChunkForgotten(pid, p, null, worldId, cx, 0);
                                }
                            }
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        } finally {
                            done.countDown();
                        }
                    });
                }

                assertTrue(done.await(10, TimeUnit.SECONDS));
                for (UUID pid : playerIds) {
                    ingress.sessions().detachPlayer(pid);
                }
                drainShards(loops, playerIds.toArray(UUID[]::new));

                assertNull(failure.get(), () -> "Unexpected concurrency error: " + failure.get());
                assertEquals(0, engine.activeSceneCount());
                assertEquals(0, ingress.registeredRouteCount());
                for (UUID pid : playerIds) {
                    assertNull(spatial.snapshot(pid));
                }
            }
        }
    }

    private static void drainShards(ShardedEventLoopGroup loops, UUID... playerIds) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(playerIds.length);
        for (UUID pid : playerIds) {
            loops.executeFor(pid, latch::countDown);
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS));
    }

    private static World stubWorld(UUID uid) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> "test_world";
                    case "getViewDistance" -> 6;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "StubWorld(" + uid + ")";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static Player stubPlayer(UUID uid, World world) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "isOnline" -> true;
                    case "getWorld" -> world;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "StubPlayer(" + uid + ")";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static final class RecordingDelivery extends SceneDelivery {
        record Event(UUID playerId, String mode, Packet<?> packet) {}

        private static final Object READY = new Object();
        final List<Event> events = new CopyOnWriteArrayList<>();

        void clear() {
            events.clear();
        }

        boolean hasEvent(UUID playerId, String mode, Class<?> packetClass) {
            for (Event e : events) {
                if (e.playerId.equals(playerId) && e.mode.equals(mode) && packetClass.isInstance(e.packet)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public @Nullable Object resolveReady(Player player, @Nullable Connection hinted) {
            return READY;
        }

        @Override
        public void sendSingle(Player player, Object readyConn, Packet<?> packet) {
            events.add(new Event(player.getUniqueId(), "send-single", packet));
        }

        @Override
        public void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> packets) {
            for (Packet<?> p : packets) {
                events.add(new Event(player.getUniqueId(), "send-bundle", p));
            }
        }

        @Override
        public void broadcastSingle(Collection<SceneViewerState.ViewerEntry> viewers, Packet<? super ClientGamePacketListener> packet, boolean localized) {
            String mode = localized ? "broadcast-single-localized" : "broadcast-single";
            for (SceneViewerState.ViewerEntry v : viewers) {
                events.add(new Event(v.playerId(), mode, packet));
            }
        }

        @Override
        public void broadcastBundle(Collection<SceneViewerState.ViewerEntry> viewers, List<Packet<? super ClientGamePacketListener>> packets, boolean localized) {
            String mode = localized ? "broadcast-bundle-localized" : "broadcast-bundle";
            for (SceneViewerState.ViewerEntry v : viewers) {
                for (Packet<?> p : packets) {
                    events.add(new Event(v.playerId(), mode, p));
                }
            }
        }

        @Override
        public void runInFrame(Runnable work) {
            work.run();
        }
    }

    @Test
    void displayFramesShareOneMetadataPacketAndSkipUnchangedValues() throws Exception {
        var worldId = UUID.randomUUID();
        var world = stubWorld(worldId);
        var delivery = new RecordingDelivery();
        var ids = new AtomicInteger(22_000);
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        try (var loops = new ShardedEventLoopGroup("frames", 2, null, e -> { throw new AssertionError(e); });
             var ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             var spatial = new PlayerSpatialService(ingress);
             var engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            var node = SceneSpec.TextNode.simple(Component.text("pet"));
            var frame = node.withDisplayTransform(
                    new Vector3f(1.5F, 1.5F, 1.5F),
                    new org.joml.Quaternionf(0.0F, 1.0F, 0.0F, 0.0F),
                    4
            );
            var scene = engine.spawn(world, 8, 64, 8, 0, 0, List.of(node),
                    SceneOptions.DEFAULT.withViewRadius(32));
            var obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            for (var id : List.of(a, b)) {
                var player = stubPlayer(id, world);
                obs.onPlayerPose(id, player, null, worldId, 8, 64, 8, 0.0F, 0.0F, true, true, true);
                obs.onPlayerChunkSent(id, player, null, worldId, 0, 0);
            }
            drainShards(loops, a, b);
            assertEquals(2, scene.viewerCount());
            delivery.clear();
            scene.updateNode(0, frame);
            assertEquals(2, delivery.events.size());
            assertTrue(delivery.events.getFirst().packet() instanceof ClientboundSetEntityDataPacket);
            assertTrue(delivery.events.getFirst().packet() == delivery.events.getLast().packet());
            delivery.clear();
            scene.updateNode(0, frame);
            assertTrue(delivery.events.isEmpty());
        }
    }
}

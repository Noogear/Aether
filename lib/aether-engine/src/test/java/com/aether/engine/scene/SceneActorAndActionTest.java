package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.protocol.ProtocolIngress;
import com.aether.engine.scene.ActorAppearance.ArmorStandRig;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.ActorAppearance.MobProfile;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.spatial.PlayerSpatialService;
import io.netty.util.concurrent.FastThreadLocalThread;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.Rotations;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SwingAnimationType;
import net.minecraft.world.item.component.ResolvableProfile;
import org.bukkit.World;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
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
 * Verifies Paper 26.3 zero-reflection entity metadata accessors, {@link NativeEntityCompiler}
 * NBT shorthand &amp; diffing, unified {@link SceneSpec.MobNode} overlay restoration, {@link SceneSpec.MannequinNode}
 * signed skin delivery, and all 5 {@link SceneAction} protocol pulse types.
 */
final class SceneActorAndActionTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void nativeEntityAccessorsMatchPaper263PublicAndProtectedAnchors() {
        assertEquals(0, NativeEntityAccessors.ID_ENTITY_FLAGS);
        assertEquals(6, NativeEntityAccessors.ID_POSE);
        assertEquals(Avatar.DATA_PLAYER_MODE_CUSTOMISATION.id(), NativeEntityAccessors.ID_AVATAR_SKIN_LAYERS);
        assertEquals(NativeEntityAccessors.ID_MANNEQUIN_PROFILE + 1, NativeEntityAccessors.ID_MANNEQUIN_IMMOVABLE);
        assertEquals(NativeEntityAccessors.ID_MANNEQUIN_PROFILE + 2, NativeEntityAccessors.ID_MANNEQUIN_DESCRIPTION);
        assertEquals(ArmorStand.DATA_CLIENT_FLAGS.id(), NativeEntityAccessors.ID_ARMOR_STAND_FLAGS);
        assertEquals(ArmorStand.DATA_HEAD_POSE.id(), NativeEntityAccessors.ID_ARMOR_STAND_HEAD);
        assertEquals(ArmorStand.DATA_RIGHT_LEG_POSE.id(), NativeEntityAccessors.ID_ARMOR_STAND_RIGHT_LEG);
        assertEquals(net.minecraft.world.entity.Pose.CROUCHING, NativeEntityAccessors.toNmsPose(Pose.SNEAKING));
        assertEquals(net.minecraft.world.entity.Pose.ROARING, NativeEntityAccessors.toNmsPose(Pose.ROARING));
        assertEquals(Pose.values().length, net.minecraft.world.entity.Pose.values().length);
        for (Pose p : Pose.values()) {
            assertEquals(p.ordinal(), NativeEntityAccessors.toNmsPose(p).ordinal());
        }
    }

    @Test
    void nativeEntityCompilerNormalizesShorthandsAndComputesMinimalSortedDiffs() {
        CompoundTag tag = NativeEntityCompiler.toCompoundTag(Map.of(
                "baby", true,
                "sitting", true,
                "no-gravity", true,
                "variant", "minecraft:woods",
                "CollarColor", 14
        ));
        assertTrue(tag.getBooleanOr("IsBaby", false));
        assertEquals(-24_000, tag.getIntOr("Age", 0));
        assertTrue(tag.getBooleanOr("Sitting", false));
        assertTrue(tag.getBooleanOr("NoGravity", false));
        assertEquals("minecraft:woods", tag.getStringOr("variant", ""));
        assertEquals(14, tag.getIntOr("CollarColor", -1));

        DataValue<?>[] base = {
                new DataValue<>(16, EntityDataSerializers.BOOLEAN, false),
                new DataValue<>(17, EntityDataSerializers.BYTE, (byte) 0x00),
                new DataValue<>(19, EntityDataSerializers.INT, 3)
        };
        DataValue<?>[] target = {
                new DataValue<>(16, EntityDataSerializers.BOOLEAN, true),
                new DataValue<>(17, EntityDataSerializers.BYTE, (byte) 0x00),
                new DataValue<>(20, EntityDataSerializers.BOOLEAN, true)
        };
        DataValue<?>[] diff = NativeEntityCompiler.diffValues(base, target);
        assertEquals(2, diff.length);
        assertEquals(16, diff[0].id());
        assertEquals(Boolean.TRUE, diff[0].value());
        assertEquals(20, diff[1].id());
        assertEquals(Boolean.TRUE, diff[1].value());

        // Cold-path runtime guard MUST reject Netty / ShardedEventLoop FastThreadLocalThread invocations
        var rejected = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        FastThreadLocalThread shardLike = new FastThreadLocalThread(() -> {
            try {
                EntityStatePatch.compile(EntityType.WOLF, Map.of("baby", true));
            } catch (Throwable ex) {
                rejected.set(ex);
            }
        });
        shardLike.start();
        try {
            shardLike.join(3000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        assertInstanceOf(IllegalStateException.class, rejected.get());
    }

    @Test
    void actorNodeEncodesBaseOverlayRigScaleAndRestoresDefaultsWhenOverlayClears() {
        DataValue<?>[] defaults = {
                new DataValue<>(16, EntityDataSerializers.BOOLEAN, false),
                new DataValue<>(17, EntityDataSerializers.BYTE, (byte) 0x00)
        };
        EntityStatePatch basePatch = EntityStatePatch.ofRaw(
                EntityType.FOX,
                new DataValue<?>[]{ new DataValue<>(16, EntityDataSerializers.BOOLEAN, true) },
                defaults, 0.6F, 0.7F, 0.4F
        );
        EntityStatePatch sleepOverlay = EntityStatePatch.ofRaw(
                EntityType.FOX,
                new DataValue<?>[]{ new DataValue<>(17, EntityDataSerializers.BYTE, (byte) 0x20) },
                defaults, 0.6F, 0.7F, 0.4F
        );

        MobProfile baseProfile = MobProfile.DEFAULT
                .withCustomName(Component.text("Kitsune"), true)
                .withPose(Pose.STANDING)
                .withScale(0.65D);
        SceneSpec.MobNode awake = new SceneSpec.MobNode(
                EntityType.FOX, SceneSpec.ZERO_VEC, baseProfile, basePatch, null, Map.of(), null
        );
        SceneSpec.MobNode sleeping = awake.withOverlay(sleepOverlay).withProfile(baseProfile.withPose(Pose.SLEEPING));

        // Initial spawn emits AddEntity + Metadata + RotateHead + Attributes(SCALE)
        List<Packet<? super ClientGamePacketListener>> spawn = new ArrayList<>();
        SceneMetadataCodec.appendSpawnPackets(7001, UUID.randomUUID(), 1.0, 64.0, 2.0, 45.0F, 0.0F, awake, spawn);
        assertEquals(4, spawn.size());
        assertInstanceOf(ClientboundAddEntityPacket.class, spawn.get(0));
        ClientboundSetEntityDataPacket meta = assertInstanceOf(ClientboundSetEntityDataPacket.class, spawn.get(1));
        assertInstanceOf(ClientboundRotateHeadPacket.class, spawn.get(2));
        ClientboundUpdateAttributesPacket scalePkt = assertInstanceOf(ClientboundUpdateAttributesPacket.class, spawn.get(3));
        assertEquals(0.65D, scalePkt.getValues().get(0).base(), 1e-6D);
        assertEquals(Boolean.TRUE, findDataValue(meta, 16));

        // Applying sleep overlay emits ONLY id=17 and POSE
        ClientboundSetEntityDataPacket sleepDiff = SceneMetadataDiff.buildMetadataDiffPacket(7001, awake, sleeping);
        assertNotNull(sleepDiff);
        assertEquals(2, sleepDiff.packedItems().size());
        assertEquals((byte) 0x20, findDataValue(sleepDiff, 17));
        assertEquals(net.minecraft.world.entity.Pose.SLEEPING, findDataValue(sleepDiff, NativeEntityAccessors.ID_POSE));

        // Clearing sleep overlay MUST restore id=17 back to default 0x00 and POSE to STANDING
        ClientboundSetEntityDataPacket wakeDiff = SceneMetadataDiff.buildMetadataDiffPacket(7001, sleeping, awake);
        assertNotNull(wakeDiff);
        assertEquals((byte) 0x00, findDataValue(wakeDiff, 17));
        assertEquals(net.minecraft.world.entity.Pose.STANDING, findDataValue(wakeDiff, NativeEntityAccessors.ID_POSE));

        // ArmorStand 6-limb rig incremental diff emits ONLY the modified limb
        ArmorStandRig rigA = ArmorStandRig.DEFAULT;
        ArmorStandRig rigB = rigA.withRightArm(new Vector3f(-45.0F, 10.0F, 5.0F));
        SceneSpec.MobNode standA = new SceneSpec.MobNode(
                EntityType.ARMOR_STAND, SceneSpec.ZERO_VEC, MobProfile.DEFAULT.withArmorStandRig(rigA), null, null, Map.of(), null
        );
        SceneSpec.MobNode standB = standA.withProfile(MobProfile.DEFAULT.withArmorStandRig(rigB));
        ClientboundSetEntityDataPacket rigDiff = SceneMetadataDiff.buildMetadataDiffPacket(7002, standA, standB);
        assertNotNull(rigDiff);
        assertEquals(1, rigDiff.packedItems().size());
        assertEquals(NativeEntityAccessors.ID_ARMOR_STAND_RIGHT_ARM, rigDiff.packedItems().get(0).id());
        assertEquals(new Rotations(-45.0F, 10.0F, 5.0F), rigDiff.packedItems().get(0).value());
    }

    @Test
    void mannequinNodeEncodesSignedProfileHotSwapsSkinAndPreservesFlags() {
        ResolvedSkin skinA = new ResolvedSkin("eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHBzOi8vZXhhbXBsZS5jb20vYSJ9fX0=", "sigA");
        ResolvedSkin skinB = new ResolvedSkin("eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHBzOi8vZXhhbXBsZS5jb20vYiJ9fX0=", "sigB");
        MannequinStyle style = MannequinStyle.DEFAULT
                .withCustomName(Component.text("Companion"), true)
                .withDescription(Component.text("Loyal Pet"))
                .withLeftHanded(true)
                .withScale(0.5D);
        SceneSpec.MannequinNode nodeA = new SceneSpec.MannequinNode(SceneSpec.ZERO_VEC, skinA, style, Map.of(), null);

        List<Packet<? super ClientGamePacketListener>> spawn = new ArrayList<>();
        SceneMetadataCodec.appendSpawnPackets(8001, UUID.randomUUID(), 0.0, 64.0, 0.0, 0.0F, 0.0F, nodeA, spawn);
        ClientboundAddEntityPacket add = assertInstanceOf(ClientboundAddEntityPacket.class, spawn.get(0));
        assertEquals(EntityTypes.MANNEQUIN, add.getType());

        ClientboundSetEntityDataPacket meta = assertInstanceOf(ClientboundSetEntityDataPacket.class, spawn.get(1));
        ResolvableProfile encodedProfile = assertInstanceOf(ResolvableProfile.class, findDataValue(meta, NativeEntityAccessors.ID_MANNEQUIN_PROFILE));
        var props = encodedProfile.partialProfile().properties().get(ResolvedSkin.TEXTURES_PROPERTY);
        assertEquals(1, props.size());
        var texProp = props.iterator().next();
        assertEquals(skinA.value(), texProp.value());
        assertEquals("sigA", texProp.signature());
        assertEquals(HumanoidArm.LEFT, findDataValue(meta, NativeEntityAccessors.ID_AVATAR_MAIN_HAND));
        assertEquals(Mannequin.ALL_LAYERS, findDataValue(meta, NativeEntityAccessors.ID_AVATAR_SKIN_LAYERS));
        assertEquals(Boolean.TRUE, findDataValue(meta, NativeEntityAccessors.ID_MANNEQUIN_IMMOVABLE));

        // Hot-swapping skin emits ONLY a single DATA_PROFILE metadata entry (zero respawn, zero PlayerInfo)
        SceneSpec.MannequinNode nodeB = nodeA.withSkin(skinB);
        ClientboundSetEntityDataPacket skinDiff = SceneMetadataDiff.buildMetadataDiffPacket(8001, nodeA, nodeB);
        assertNotNull(skinDiff);
        assertEquals(1, skinDiff.packedItems().size());
        assertEquals(NativeEntityAccessors.ID_MANNEQUIN_PROFILE, skinDiff.packedItems().get(0).id());
        ResolvableProfile swapped = assertInstanceOf(ResolvableProfile.class, skinDiff.packedItems().get(0).value());
        assertEquals("sigB", swapped.partialProfile().properties().get(ResolvedSkin.TEXTURES_PROPERTY).iterator().next().signature());
        assertNull(SceneMetadataDiff.buildMetadataDiffPacket(8001, nodeB, nodeB));
    }

    @Test
    void allFiveSceneActionTypesEncodeZeroReflectionPacketsAndBroadcastViaSceneHandle() throws Exception {
        // Direct packet assertions for all 5 MC 26.3 action channels
        var swing = assertInstanceOf(ClientboundSwingAnimationPacket.class,
                NativeEntityAccessors.buildActionPacket(9001, SceneAction.swing(EquipmentSlot.OFF_HAND, SceneAction.SwingStyle.STAB, 8)));
        assertEquals(9001, swing.entityId());
        assertEquals(InteractionHand.OFF_HAND, swing.hand());
        assertEquals(SwingAnimationType.STAB, swing.animation().type());
        assertEquals(8, swing.animation().duration());

        var hurt = assertInstanceOf(ClientboundHurtAnimationPacket.class,
                NativeEntityAccessors.buildActionPacket(9001, SceneAction.hurt(135.0F)));
        assertEquals(9001, hurt.id());
        assertEquals(135.0F, hurt.yaw(), 1e-4F);

        var event = assertInstanceOf(ClientboundEntityEventPacket.class,
                NativeEntityAccessors.buildActionPacket(9001, SceneAction.shakeWetness()));
        assertEquals((byte) 8, event.getEventId());

        var anim = assertInstanceOf(ClientboundAnimatePacket.class,
                NativeEntityAccessors.buildActionPacket(9001, SceneAction.criticalHit()));
        assertEquals(9001, anim.getId());
        assertEquals(ClientboundAnimatePacket.CRITICAL_HIT, anim.getAction());

        var pax = assertInstanceOf(ClientboundSetPassengersPacket.class,
                NativeEntityAccessors.buildActionPacket(9001, SceneAction.mount(101, 202)));
        assertEquals(9001, pax.getVehicle());
        assertArrayEquals(new int[]{101, 202}, pax.getPassengers());

        // End-to-end SceneHandle.triggerAction / triggerActions + scale/equipment diffing
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID playerId = UUID.randomUUID();
        Player viewer = stubPlayer(playerId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(20_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("actor-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolIngress ingress = new ProtocolIngress(loops);
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, ignored -> idSeq.incrementAndGet())) {
            loops.startAll();
            PlayerPacketObserver obs = EngineInternals.spatialOf(spatial).packetObserver();
            ItemStack sword = CraftItemStack.asBukkitMirror(
                    new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY)
            );
            SceneSpec.MannequinNode companion = new SceneSpec.MannequinNode(
                    SceneSpec.ZERO_VEC, null, MannequinStyle.DEFAULT, Map.of(EquipmentSlot.HAND, sword), null
            );
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, companion);

            obs.onPlayerChunkSent(playerId, viewer, null, worldId, 0, 0);
            obs.onPlayerPosition(playerId, viewer, null, worldId, 10.0, 64.0, 10.0);
            CountDownLatch drained = new CountDownLatch(1);
            loops.executeFor(playerId, drained::countDown);
            assertTrue(drained.await(3, TimeUnit.SECONDS));
            assertEquals(1, handle.viewerCount());
            assertTrue(delivery.hasPacket(ClientboundSetEquipmentPacket.class));

            delivery.clear();
            handle.triggerAction(0, SceneAction.swingMainHand());
            assertTrue(delivery.hasPacket(ClientboundSwingAnimationPacket.class));

            delivery.clear();
            handle.triggerActions(0, List.of(SceneAction.sonicCharge(), SceneAction.hurt(90.0F)));
            assertTrue(delivery.hasPacket(ClientboundEntityEventPacket.class));
            assertTrue(delivery.hasPacket(ClientboundHurtAnimationPacket.class));

            delivery.clear();
            handle.updateNode(0, companion.withStyle(MannequinStyle.DEFAULT.withScale(0.4D)));
            assertTrue(delivery.hasPacket(ClientboundUpdateAttributesPacket.class));
            assertThrows(IllegalArgumentException.class, () -> handle.updateNode(0,
                    SceneSpec.MobNode.simple(EntityType.WOLF, null)));
            assertFalse(delivery.packets.isEmpty());
            handle.close();
        }
    }

    private static @Nullable Object findDataValue(ClientboundSetEntityDataPacket packet, int id) {
        for (DataValue<?> entry : packet.packedItems()) {
            if (entry.id() == id) return entry.value();
        }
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
        final List<Packet<?>> packets = new CopyOnWriteArrayList<>();

        void clear() { packets.clear(); }
        boolean hasPacket(Class<?> cls) { return packets.stream().anyMatch(cls::isInstance); }

        @Override boolean isReady(Player player, @Nullable Connection hinted) { return true; }
        @Override void sendSingle(Player player, @Nullable Connection hinted, Packet<?> packet) { packets.add(packet); }
        @Override void sendBundle(Player player, @Nullable Connection hinted, List<Packet<? super ClientGamePacketListener>> batch) { packets.addAll(batch); }
        @Override void broadcastSingle(Collection<ManagedScene.ViewerEntry> v, Packet<? super ClientGamePacketListener> p, boolean l) { packets.add(p); }
        @Override void broadcastBundle(Collection<ManagedScene.ViewerEntry> v, List<Packet<? super ClientGamePacketListener>> b, boolean l) { packets.addAll(b); }
        @Override void runInFrame(Runnable work) { work.run(); }
    }
}

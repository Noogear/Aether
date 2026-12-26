package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.scene.ActorAppearance.ArmorStandRig;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.ActorAppearance.MobProfile;
import com.aether.engine.session.SessionRegistry;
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
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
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
        assertEquals(8, NativeEntityAccessors.ID_LIVING_FLAGS);
        assertEquals((byte) (1 << 0), ActorAppearance.ENTITY_FLAG_ON_FIRE);
        assertEquals((byte) (1 << 5), ActorAppearance.ENTITY_FLAG_INVISIBLE);
        assertEquals((byte) (1 << 6), ActorAppearance.ENTITY_FLAG_GLOWING);
        assertEquals((byte) (1 << 7), ActorAppearance.ENTITY_FLAG_FALL_FLYING);
        assertEquals(ActorAppearance.LIVING_FLAG_USING_ITEM, (byte) NativeEntityAccessors.BIT_LIVING_USING);
        assertEquals(ActorAppearance.LIVING_FLAG_OFF_HAND, (byte) NativeEntityAccessors.BIT_LIVING_OFF_HAND);
        assertEquals(ActorAppearance.LIVING_FLAG_SPIN_ATTACK, (byte) NativeEntityAccessors.BIT_LIVING_SPIN_ATTACK);
        assertEquals(Avatar.DATA_PLAYER_MODE_CUSTOMISATION.id(), NativeEntityAccessors.ID_AVATAR_SKIN_LAYERS);
        assertEquals(NativeEntityAccessors.ID_MANNEQUIN_PROFILE + 1, NativeEntityAccessors.ID_MANNEQUIN_IMMOVABLE);
        assertEquals(NativeEntityAccessors.ID_MANNEQUIN_PROFILE + 2, NativeEntityAccessors.ID_MANNEQUIN_DESCRIPTION);
        assertEquals(ArmorStand.DATA_CLIENT_FLAGS.id(), NativeEntityAccessors.ID_ARMOR_STAND_FLAGS);
        assertEquals(ArmorStand.DATA_HEAD_POSE.id(), NativeEntityAccessors.ID_ARMOR_STAND_HEAD);
        assertEquals(ArmorStand.DATA_RIGHT_LEG_POSE.id(), NativeEntityAccessors.ID_ARMOR_STAND_RIGHT_LEG);
        assertEquals(net.minecraft.world.entity.Pose.CROUCHING, EngineInternals.toNmsPose(Pose.SNEAKING));
        assertEquals(net.minecraft.world.entity.Pose.ROARING, EngineInternals.toNmsPose(Pose.ROARING));
        assertEquals(Pose.values().length, net.minecraft.world.entity.Pose.values().length);
        for (Pose p : Pose.values()) {
            assertEquals(p.ordinal(), EngineInternals.toNmsPose(p).ordinal());
        }
    }

    @Test
    void nativeEntityCompilerConvertsPureNbtAndComputesMinimalSortedDiffs() {
        Map<String, Object> builtNbt = EntityStatePatch.builder(EntityType.WOLF)
                .baby(true)
                .sitting(true)
                .noGravity(true)
                .nbt("variant", "minecraft:woods")
                .nbt("CollarColor", 14)
                .toRequest()
                .nbt();
        CompoundTag tag = NativeEntityCompiler.toCompoundTag(builtNbt);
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

        // Netty callbacks are unsafe even without an engine shard binding.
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
    void nativeCompilationRejectsBorrowedWorkersInsideShardScope() throws Exception {
        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        })) {
            loops.shardFor(0).submit(() -> assertThrows(IllegalStateException.class,
                    NativeEntityCompiler::ensureNotEventLoopOrShardThread), 2, TimeUnit.SECONDS)
                    .get(3, TimeUnit.SECONDS);
            NativeEntityCompiler.ensureNotEventLoopOrShardThread();
        }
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
        assertNull(findDataValue(meta, NativeEntityAccessors.ID_LIVING_FLAGS));
    }

    @Test
    void playerEntityFlagsLivingUseStatesAndMobLivingFlagsEmitMinimalDiffs() {
        MannequinStyle idle = MannequinStyle.DEFAULT;
        SceneSpec.MannequinNode idleNode = new SceneSpec.MannequinNode(SceneSpec.ZERO_VEC, null, idle, Map.of(), null);

        // Crouching sets both Pose.SNEAKING (-> NMS CROUCHING) and ENTITY_FLAG_CROUCHING (0x02)
        MannequinStyle crouching = idle.withCrouching(true);
        assertTrue(crouching.crouching());
        assertEquals(Pose.SNEAKING, crouching.pose());
        ClientboundSetEntityDataPacket crouchDiff = SceneMetadataDiff.buildMetadataDiffPacket(8101, idleNode, idleNode.withStyle(crouching));
        assertNotNull(crouchDiff);
        assertEquals(2, crouchDiff.packedItems().size());
        assertEquals(ActorAppearance.ENTITY_FLAG_CROUCHING, findDataValue(crouchDiff, NativeEntityAccessors.ID_ENTITY_FLAGS));
        assertEquals(net.minecraft.world.entity.Pose.CROUCHING, findDataValue(crouchDiff, NativeEntityAccessors.ID_POSE));

        // Disabling crouch while sleeping preserves SLEEPING pose
        MannequinStyle sleepingThenUncrouch = crouching.withPose(Pose.SLEEPING).withCrouching(false);
        assertFalse(sleepingThenUncrouch.crouching());
        assertEquals(Pose.SLEEPING, sleepingThenUncrouch.pose());

        // Sprinting, swimming, fall-flying (elytra), off-hand shield blocking, and riptide spin attack
        MannequinStyle active = idle
                .withSprinting(true)
                .withFallFlying(true)
                .withUsingHand(EquipmentSlot.OFF_HAND)
                .withSpinAttack(true);
        assertTrue(active.sprinting() && active.fallFlying() && active.usingItem() && active.usingOffHand() && active.spinAttack());
        byte expectedEntityFlags = (byte) (ActorAppearance.ENTITY_FLAG_SPRINTING | ActorAppearance.ENTITY_FLAG_FALL_FLYING);
        byte expectedLivingFlags = (byte) (ActorAppearance.LIVING_FLAG_USING_OFF_HAND | ActorAppearance.LIVING_FLAG_SPIN_ATTACK);
        assertEquals(expectedEntityFlags, active.entityFlags());
        assertEquals(expectedLivingFlags, active.livingFlags());
        // Clearing hand use keeps SPIN_ATTACK intact
        MannequinStyle spinOnly = active.withUsingHand(null);
        assertFalse(spinOnly.usingItem());
        assertTrue(spinOnly.spinAttack());
        assertEquals(ActorAppearance.LIVING_FLAG_SPIN_ATTACK, spinOnly.livingFlags());
        assertThrows(IllegalArgumentException.class, () -> idle.withUsingHand(EquipmentSlot.HEAD));

        // Main-hand bow draw on Mannequin emits ONLY ID_LIVING_FLAGS = 0x01
        SceneSpec.MannequinNode drawingBow = idleNode.withStyle(idle.withUsingHand(EquipmentSlot.HAND));
        ClientboundSetEntityDataPacket bowDiff = SceneMetadataDiff.buildMetadataDiffPacket(8101, idleNode, drawingBow);
        assertNotNull(bowDiff);
        assertEquals(1, bowDiff.packedItems().size());
        assertEquals(ActorAppearance.LIVING_FLAG_USING_MAIN_HAND, findDataValue(bowDiff, NativeEntityAccessors.ID_LIVING_FLAGS));

        // MobNode livingFlags omitted at spawn when 0 (safe for non-LivingEntity like BOAT), emitted on diff when set
        SceneSpec.MobNode skeleton = SceneSpec.MobNode.simple(EntityType.SKELETON, null);
        List<Packet<? super ClientGamePacketListener>> mobSpawn = new ArrayList<>();
        SceneMetadataCodec.appendSpawnPackets(8102, UUID.randomUUID(), 0, 64, 0, 0F, 0F, skeleton, mobSpawn);
        ClientboundSetEntityDataPacket mobMeta = assertInstanceOf(ClientboundSetEntityDataPacket.class, mobSpawn.get(1));
        assertNull(findDataValue(mobMeta, NativeEntityAccessors.ID_LIVING_FLAGS));
        SceneSpec.MobNode aiming = skeleton.withProfile(skeleton.profile().withUsingHand(EquipmentSlot.HAND));
        ClientboundSetEntityDataPacket mobAimDiff = SceneMetadataDiff.buildMetadataDiffPacket(8102, skeleton, aiming);
        assertNotNull(mobAimDiff);
        assertEquals(1, mobAimDiff.packedItems().size());
        assertEquals(ActorAppearance.LIVING_FLAG_USING_MAIN_HAND, findDataValue(mobAimDiff, NativeEntityAccessors.ID_LIVING_FLAGS));
    }

    @Test
    void independentHeadYawAndSinglePacketMoveFastPathsAvoidRedundantBundles() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID playerId = UUID.randomUUID();
        Player viewer = stubPlayer(playerId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger idSeq = new AtomicInteger(30_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            SceneSpec.MannequinNode npc = new SceneSpec.MannequinNode(
                    SceneSpec.ZERO_VEC, null, MannequinStyle.DEFAULT, Map.of(), null
            );
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, npc);
            obs.onPlayerChunkSent(playerId, viewer, null, worldId, 0, 0);
            obs.onPlayerPose(playerId, viewer, null, worldId, 10.0, 64.0, 10.0, 0.0F, 0.0F, true, true, true);
            CountDownLatch drained = new CountDownLatch(1);
            loops.executeFor(playerId, drained::countDown);
            assertTrue(drained.await(3, TimeUnit.SECONDS));
            assertEquals(1, handle.viewerCount());

            // 1. rotateHead emits a single non-bundled RotateHeadPacket without turning body yaw
            delivery.clear();
            handle.rotateHead(120.0F);
            assertEquals(0.0F, handle.yaw(), 1e-4F);
            assertEquals(120.0F, handle.headYaw(), 1e-4F);
            assertEquals(1, delivery.singleCalls);
            assertEquals(0, delivery.bundleCalls);
            assertEquals(1, delivery.packets.size());
            assertInstanceOf(ClientboundRotateHeadPacket.class, delivery.packets.get(0));

            // 2. Quantized duplicate headYaw emits 0 packets
            delivery.clear();
            handle.rotateHead(120.1F);
            assertTrue(delivery.packets.isEmpty());

            // 3. Straight walk keeping headYaw unchanged emits ONLY a single Pos packet (no RotateHead, no Bundle)
            delivery.clear();
            handle.move(9.0, 64.0, 8.0, 0.0F, 0.0F, 120.0F);
            assertEquals(1, delivery.singleCalls);
            assertEquals(0, delivery.bundleCalls);
            assertEquals(1, delivery.packets.size());
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, delivery.packets.get(0));

            // 4. In-place body rotation keeping headYaw unchanged emits ONLY a single Rot packet
            delivery.clear();
            handle.move(9.0, 64.0, 8.0, 45.0F, 10.0F, 120.0F);
            assertEquals(1, delivery.singleCalls);
            assertEquals(0, delivery.bundleCalls);
            assertEquals(1, delivery.packets.size());
            assertInstanceOf(ClientboundMoveEntityPacket.Rot.class, delivery.packets.get(0));

            // 5. Move + body turn + independent head turn emits bundled PosRot + RotateHead
            delivery.clear();
            handle.move(10.0, 64.0, 8.0, 90.0F, 0.0F, -90.0F);
            assertEquals(0, delivery.singleCalls);
            assertEquals(1, delivery.bundleCalls);
            assertEquals(2, delivery.packets.size());
            assertInstanceOf(ClientboundMoveEntityPacket.PosRot.class, delivery.packets.get(0));
            assertInstanceOf(ClientboundRotateHeadPacket.class, delivery.packets.get(1));
            assertEquals(90.0F, handle.yaw(), 1e-4F);
            assertEquals(-90.0F, handle.headYaw(), 1e-4F);

            // 6. Legacy 5-arg move keeps headYaw synchronized with yaw
            delivery.clear();
            handle.move(11.0, 64.0, 8.0, 180.0F, 0.0F);
            assertEquals(180.0F, handle.headYaw(), 1e-4F);
            assertTrue(delivery.hasPacket(ClientboundMoveEntityPacket.PosRot.class));
            assertTrue(delivery.hasPacket(ClientboundRotateHeadPacket.class));

            // 7. TextNode without head rotation emits 0 packets on rotateHead
            SceneHandle textHandle = engine.spawn(world, 8.0, 66.0, 8.0, SceneSpec.TextNode.simple(Component.text("Hi")));
            delivery.clear();
            textHandle.rotateHead(90.0F);
            assertTrue(delivery.packets.isEmpty());

            // 8. updateAndAct atomically bundles pose/flag update + action into 1 bundle; runInFrame delegates cleanly
            delivery.clear();
            engine.runInFrame(() -> handle.updateAndAct(
                    0,
                    npc.withStyle(MannequinStyle.DEFAULT.withUsingHand(EquipmentSlot.HAND)),
                    SceneAction.swingMainHand()
            ));
            assertEquals(1, delivery.bundleCalls);
            assertEquals(2, delivery.packets.size());
            assertTrue(delivery.hasPacket(ClientboundSetEntityDataPacket.class));
            assertTrue(delivery.hasPacket(ClientboundSwingAnimationPacket.class));

            textHandle.close();
            handle.close();
        }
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

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, null, ignored -> idSeq.incrementAndGet())) {
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            ItemStack sword = CraftItemStack.asBukkitMirror(
                    new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY)
            );
            SceneSpec.MannequinNode companion = new SceneSpec.MannequinNode(
                    SceneSpec.ZERO_VEC, null, MannequinStyle.DEFAULT, Map.of(EquipmentSlot.HAND, sword), null
            );
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, companion);

            obs.onPlayerChunkSent(playerId, viewer, null, worldId, 0, 0);
            obs.onPlayerPose(playerId, viewer, null, worldId, 10.0, 64.0, 10.0, 0.0F, 0.0F, true, true, true);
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
        private static final Object READY = new Object();
        final List<Packet<?>> packets = new CopyOnWriteArrayList<>();
        int singleCalls;
        int bundleCalls;

        void clear() { packets.clear(); singleCalls = 0; bundleCalls = 0; }
        boolean hasPacket(Class<?> cls) { return packets.stream().anyMatch(cls::isInstance); }

        @Override @Nullable Object resolveReady(Player player, @Nullable Connection hinted) { return READY; }
        @Override void sendSingle(Player player, Object readyConn, Packet<?> packet) { singleCalls++; packets.add(packet); }
        @Override void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> batch) { bundleCalls++; packets.addAll(batch); }
        @Override void broadcastSingle(Collection<SceneViewerState.ViewerEntry> v, Packet<? super ClientGamePacketListener> p, boolean l) { singleCalls++; packets.add(p); }
        @Override void broadcastBundle(Collection<SceneViewerState.ViewerEntry> v, List<Packet<? super ClientGamePacketListener>> b, boolean l) { bundleCalls++; packets.addAll(b); }
        @Override void runInFrame(Runnable work) { work.run(); }
    }
}

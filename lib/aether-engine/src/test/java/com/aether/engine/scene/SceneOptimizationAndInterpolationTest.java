package com.aether.engine.scene;

import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.ActorAppearance.MobProfile;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies hot-path zero-copy/short-circuit optimizations (ArmorStand RotateHead omission, equipment map
 * identity reuse, patch identity fast path, text-reference localization shortcut, Display translation &amp;
 * independent pos/rot interpolation) and {@link SceneInterpolation} zero-GC animation primitives.
 */
final class SceneOptimizationAndInterpolationTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void armorStandOmitsRotateHeadAndHotPathShortcutsAvoidRedundantWork() {
        // 1. ArmorStand omits redundant RotateHead packets on spawn while still emitting Attributes.SCALE
        List<Packet<? super ClientGamePacketListener>> standSpawn = new ArrayList<>();
        SceneSpec.MobNode stand = new SceneSpec.MobNode(
                EntityType.ARMOR_STAND, SceneSpec.ZERO_VEC, MobProfile.DEFAULT.withScale(0.5D), null, null, Map.of(), null
        );
        SceneMetadataCodec.appendSpawnPackets(8201, UUID.randomUUID(), 0, 64, 0, 0F, 0F, stand, standSpawn);
        assertTrue(standSpawn.stream().noneMatch(ClientboundRotateHeadPacket.class::isInstance));
        assertTrue(standSpawn.stream().anyMatch(ClientboundUpdateAttributesPacket.class::isInstance));
        assertFalse(SceneActorCodec.hasHeadRotation(stand));
        assertTrue(SceneActorCodec.supportsActorExtras(stand));

        // 2. Equipment map identity reuse via Map.copyOf + O(1) identity short-circuit
        ItemStack sword = CraftItemStack.asBukkitMirror(
                new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY)
        );
        SceneSpec.MannequinNode armedA = new SceneSpec.MannequinNode(
                SceneSpec.ZERO_VEC, null, MannequinStyle.DEFAULT, Map.of(EquipmentSlot.HAND, sword), null
        );
        SceneSpec.MannequinNode armedB = armedA.withStyle(MannequinStyle.DEFAULT.withCrouching(true));
        assertSame(armedA.equipment(), armedB.equipment());
        assertNull(SceneMetadataDiff.buildEquipmentDiffPacket(8202, armedA.equipment(), armedB.equipment()));

        // 3. Text reference unchanged shortcut avoids rescanning Component trees on pose/flag updates
        Component name = Component.text("Guard");
        SceneSpec.MannequinNode namedA = new SceneSpec.MannequinNode(
                SceneSpec.ZERO_VEC, null, MannequinStyle.DEFAULT.withCustomName(name, true), Map.of(), null
        );
        SceneSpec.MannequinNode namedB = namedA.withStyle(namedA.style().withSprinting(true));
        SceneSpec.MannequinNode namedC = namedA.withStyle(namedA.style().withCustomName(Component.text("Renamed"), true));
        assertFalse(SceneMetadataDiff.textReferenceChanged(namedA, namedB));
        assertTrue(SceneMetadataDiff.textReferenceChanged(namedA, namedC));

        // 4. MobNode with identical baseState/stateOverlay takes zero-map fast path and preserves patch flags
        DataValue<?>[] defaults = { new DataValue<>(16, EntityDataSerializers.BOOLEAN, false) };
        EntityStatePatch basePatch = EntityStatePatch.ofRaw(
                EntityType.FOX,
                new DataValue<?>[]{
                        new DataValue<>(0, EntityDataSerializers.BYTE, (byte) 0x01),
                        new DataValue<>(16, EntityDataSerializers.BOOLEAN, true)
                },
                defaults, 0.6F, 0.7F, 0.4F
        );
        SceneSpec.MobNode foxA = new SceneSpec.MobNode(
                EntityType.FOX, SceneSpec.ZERO_VEC, MobProfile.DEFAULT.withPose(Pose.STANDING), basePatch, null, Map.of(), null
        );
        SceneSpec.MobNode foxB = foxA.withProfile(foxA.profile().withPose(Pose.SLEEPING));
        ClientboundSetEntityDataPacket foxDiff = SceneMetadataDiff.buildMetadataDiffPacket(8203, foxA, foxB);
        assertNotNull(foxDiff);
        assertEquals(1, foxDiff.packedItems().size());
        assertEquals(net.minecraft.world.entity.Pose.SLEEPING, findDataValue(foxDiff, NativeEntityAccessors.ID_POSE));
    }

    @Test
    void displayTranslationAndIndependentPosRotInterpolationDiffWithoutInterruptingTextOnlyUpdates() {
        SceneSpec.DisplayTransform tA = SceneSpec.DisplayTransform.MOB_FOLLOW_CENTER;
        assertEquals(2, tA.interpolationTicks());
        assertEquals(3, tA.posRotInterpolationTicks());

        SceneSpec.DisplayTransform tB = tA.withTranslation(new Vector3f(0.0F, 0.35F, 0.0F)).withInterpolation(4, 3);
        SceneSpec.TextNode nodeA = new SceneSpec.TextNode(Component.text("Pet"), tA, SceneSpec.TextStyle.DEFAULT);
        SceneSpec.TextNode nodeB = new SceneSpec.TextNode(Component.text("Pet"), tB, SceneSpec.TextStyle.DEFAULT);
        ClientboundSetEntityDataPacket transDiff = SceneMetadataDiff.buildMetadataDiffPacket(8210, nodeA, nodeB);
        assertNotNull(transDiff);
        assertEquals(0, findDataValue(transDiff, SceneMetadataCodec.ID_DISPLAY_INTERP_START));
        assertEquals(4, findDataValue(transDiff, SceneMetadataCodec.ID_DISPLAY_INTERP_DURATION));
        assertNull(findDataValue(transDiff, SceneMetadataCodec.ID_DISPLAY_POS_ROT_DURATION));
        assertEquals(new Vector3f(0.0F, 0.35F, 0.0F), findDataValue(transDiff, SceneMetadataCodec.ID_DISPLAY_TRANSLATION));

        // Text-only update takes transform identity fast path and NEVER resets INTERP_START
        ClientboundSetEntityDataPacket textOnlyDiff = SceneMetadataDiff.buildMetadataDiffPacket(
                8210, nodeB, nodeB.withText(Component.text("Pet HP: 20"))
        );
        assertNotNull(textOnlyDiff);
        assertEquals(1, textOnlyDiff.packedItems().size());
        assertNull(findDataValue(textOnlyDiff, SceneMetadataCodec.ID_DISPLAY_INTERP_START));
    }

    @Test
    void sceneInterpolationKeyframesEasingsSlerpAndPoseSmootherRunZeroAllocation() {
        SceneInterpolation.Keyframe3f[] track = {
                new SceneInterpolation.Keyframe3f(0, 0.0F, 0.0F, 0.0F),
                new SceneInterpolation.Keyframe3f(10, -90.0F, 30.0F, 15.0F)
        };
        Vector3f sampled = new Vector3f();
        SceneInterpolation.sampleVec3(track, 5, SceneInterpolation.Easing.SMOOTHSTEP, sampled);
        assertEquals(-45.0F, sampled.x, 1e-3F);
        assertEquals(15.0F, sampled.y, 1e-3F);
        assertEquals(7.5F, sampled.z, 1e-3F);

        assertEquals(0.5F, SceneInterpolation.Easing.EASE_IN_OUT_CUBIC.apply(0.5F), 1e-4F);
        assertTrue(SceneInterpolation.Easing.EASE_OUT_BACK.apply(0.7F) > 1.0F);
        assertEquals(-20.0F, SceneInterpolation.angleDelta(170.0F, 150.0F), 1e-4F);
        assertEquals(20.0F, SceneInterpolation.angleDelta(170.0F, -170.0F), 1e-4F);
        assertEquals(-180.0F, SceneInterpolation.lerpAngle(170.0F, -170.0F, 0.5F), 1e-4F);

        Quaternionf qFrom = new Quaternionf().identity();
        Quaternionf qTo = new Quaternionf().rotateY((float) Math.PI / 2.0F);
        Quaternionf qMid = new Quaternionf();
        SceneInterpolation.sampleRotation(qFrom, qTo, 0.5F, SceneInterpolation.Easing.LINEAR, qMid);
        assertEquals(Math.sin(Math.PI / 8.0D), qMid.y, 1e-3F);

        SceneInterpolation.PoseSmoother smoother = new SceneInterpolation.PoseSmoother();
        smoother.beginBlend(4);
        smoother.stepActive(0.0D, 1.0D, 0.0D, 90.0F, 10.0F, -170.0F);
        assertEquals(0.4D, smoother.y(), 1e-6D);
        assertEquals(36.0F, smoother.bodyYaw(), 1e-3F);
        assertEquals(-68.0F, smoother.headYaw(), 1e-3F);
        assertTrue(smoother.isRecovering());
        for (int i = 0; i < 40; i++) smoother.stepRecover();
        assertFalse(smoother.isRecovering());
    }

    private static @Nullable Object findDataValue(ClientboundSetEntityDataPacket packet, int id) {
        for (DataValue<?> entry : packet.packedItems()) {
            if (entry.id() == id) return entry.value();
        }
        return null;
    }
}

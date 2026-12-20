package com.aether.engine.scene;

import com.mojang.datafixers.util.Pair;
import io.papermc.paper.adventure.PaperAdventure;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.CraftEquipmentSlot;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.entity.CraftEntityType;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.joml.Quaternionfc;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Zero-reflection Paper 26.3 NMS packet &amp; {@code SynchedEntityData} encoder for {@link SceneSpec}.
 * Public anchor IDs ({@link Display#DATA_POS_ROT_INTERPOLATION_DURATION_ID},
 * {@link Display.TextDisplay#DATA_LINE_WIDTH_ID}, {@link Display.TextDisplay#DATA_BACKGROUND_COLOR_ID})
 * are verified against these constants in {@code AetherEngineVerificationTest}.
 */
final class SceneMetadataCodec {

    // Entity (0..7)
    static final int ID_ENTITY_FLAGS = 0;
    static final int ID_CUSTOM_NAME = 2;
    static final int ID_CUSTOM_NAME_VISIBLE = 3;
    static final int ID_SILENT = 4;
    static final int ID_NO_GRAVITY = 5;

    // Display (8..22)
    static final int ID_DISPLAY_INTERP_START = 8;
    static final int ID_DISPLAY_INTERP_DURATION = 9;
    static final int ID_DISPLAY_POS_ROT_DURATION = 10;
    static final int ID_DISPLAY_TRANSLATION = 11;
    static final int ID_DISPLAY_SCALE = 12;
    static final int ID_DISPLAY_LEFT_ROT = 13;
    static final int ID_DISPLAY_BILLBOARD = 15;
    static final int ID_DISPLAY_VIEW_RANGE = 17;

    // TextDisplay (23..27), ItemDisplay (23..24), BlockDisplay (23), Interaction (8..10)
    static final int ID_TEXT_VALUE = 23;
    static final int ID_TEXT_LINE_WIDTH = 24;
    static final int ID_TEXT_BACKGROUND = 25;
    static final int ID_TEXT_STYLE_FLAGS = 27;
    static final int ID_ITEM_STACK = 23;
    static final int ID_ITEM_TRANSFORM = 24;
    static final int ID_BLOCK_STATE = 23;
    static final int ID_INTERACTION_WIDTH = 8;
    static final int ID_INTERACTION_HEIGHT = 9;
    static final int ID_INTERACTION_RESPONSE = 10;

    private SceneMetadataCodec() {}

    static void appendSpawnPackets(
            int entityId,
            UUID uuid,
            double anchorX,
            double anchorY,
            double anchorZ,
            float yaw,
            float pitch,
            SceneSpec spec,
            List<Packet<? super ClientGamePacketListener>> out
    ) {
        Vector3fc offset = spec.localOffset();
        double x = anchorX + offset.x();
        double y = anchorY + offset.y();
        double z = anchorZ + offset.z();
        out.add(new ClientboundAddEntityPacket(
                entityId, uuid, x, y, z, pitch, yaw, nmsEntityType(spec), 0, Vec3.ZERO, yaw
        ));
        out.add(buildMetadataPacket(entityId, spec));
        if (spec instanceof SceneSpec.MobNode mob && !mob.equipment().isEmpty()) {
            out.add(buildEquipmentPacket(entityId, mob.equipment()));
        }
    }

    static ClientboundSetEntityDataPacket buildMetadataPacket(int entityId, SceneSpec spec) {
        List<DataValue<?>> values = new ArrayList<>(12);
        switch (spec) {
            case SceneSpec.TextNode text -> encodeTextDisplay(text, values);
            case SceneSpec.ItemNode item -> encodeItemDisplay(item, values);
            case SceneSpec.BlockNode block -> encodeBlockDisplay(block, values);
            case SceneSpec.HitboxNode box -> encodeHitbox(box, values);
            case SceneSpec.MobNode mob -> encodeMob(mob, values);
        }
        return new ClientboundSetEntityDataPacket(entityId, values);
    }

    static ClientboundTeleportEntityPacket buildMovePacket(
            int entityId,
            double anchorX,
            double anchorY,
            double anchorZ,
            float yaw,
            float pitch,
            Vector3fc localOffset
    ) {
        Vec3 pos = new Vec3(anchorX + localOffset.x(), anchorY + localOffset.y(), anchorZ + localOffset.z());
        return ClientboundTeleportEntityPacket.teleport(
                entityId, new PositionMoveRotation(pos, Vec3.ZERO, yaw, pitch), Set.of(), false
        );
    }

    static ClientboundRemoveEntitiesPacket buildRemovePacket(IntList entityIds) {
        return new ClientboundRemoveEntitiesPacket(entityIds);
    }

    static ClientboundRemoveEntitiesPacket buildRemovePacket(int... entityIds) {
        return new ClientboundRemoveEntitiesPacket(entityIds);
    }

    private static EntityType<?> nmsEntityType(SceneSpec spec) {
        return switch (spec) {
            case SceneSpec.TextNode ignored -> EntityType.TEXT_DISPLAY;
            case SceneSpec.ItemNode ignored -> EntityType.ITEM_DISPLAY;
            case SceneSpec.BlockNode ignored -> EntityType.BLOCK_DISPLAY;
            case SceneSpec.HitboxNode ignored -> EntityType.INTERACTION;
            case SceneSpec.MobNode mob -> CraftEntityType.bukkitToMinecraft(mob.entityType());
        };
    }

    private static void encodeDisplayCommon(
            Vector3fc scale,
            Quaternionfc leftRot,
            SceneSpec.Billboard billboard,
            float viewRange,
            int interpTicks,
            List<DataValue<?>> out
    ) {
        out.add(new DataValue<>(ID_DISPLAY_INTERP_START, EntityDataSerializers.INT, 0));
        out.add(new DataValue<>(ID_DISPLAY_INTERP_DURATION, EntityDataSerializers.INT, Math.max(0, interpTicks)));
        out.add(new DataValue<>(ID_DISPLAY_POS_ROT_DURATION, EntityDataSerializers.INT, Math.max(0, interpTicks)));
        out.add(new DataValue<>(ID_DISPLAY_TRANSLATION, EntityDataSerializers.VECTOR3, SceneSpec.ZERO_VEC));
        out.add(new DataValue<>(ID_DISPLAY_SCALE, EntityDataSerializers.VECTOR3, scale));
        out.add(new DataValue<>(ID_DISPLAY_LEFT_ROT, EntityDataSerializers.QUATERNION, leftRot));
        out.add(new DataValue<>(ID_DISPLAY_BILLBOARD, EntityDataSerializers.BYTE, billboard.protocolId()));
        out.add(new DataValue<>(ID_DISPLAY_VIEW_RANGE, EntityDataSerializers.FLOAT, viewRange));
    }

    private static void encodeTextDisplay(SceneSpec.TextNode text, List<DataValue<?>> out) {
        encodeDisplayCommon(text.scale(), SceneSpec.IDENTITY_QUAT, text.billboard(), text.viewRange(), text.interpolationTicks(), out);
        out.add(new DataValue<>(ID_TEXT_VALUE, EntityDataSerializers.COMPONENT, PaperAdventure.asVanilla(text.text())));
        out.add(new DataValue<>(ID_TEXT_LINE_WIDTH, EntityDataSerializers.INT, text.lineWidth()));
        out.add(new DataValue<>(ID_TEXT_BACKGROUND, EntityDataSerializers.INT, text.backgroundArgb()));
        byte style = (byte) ((text.shadow() ? Display.TextDisplay.FLAG_SHADOW : 0)
                | (text.seeThrough() ? Display.TextDisplay.FLAG_SEE_THROUGH : 0));
        out.add(new DataValue<>(ID_TEXT_STYLE_FLAGS, EntityDataSerializers.BYTE, style));
    }

    private static void encodeItemDisplay(SceneSpec.ItemNode item, List<DataValue<?>> out) {
        encodeDisplayCommon(item.scale(), item.rotation(), item.billboard(), item.viewRange(), item.interpolationTicks(), out);
        out.add(new DataValue<>(ID_ITEM_STACK, EntityDataSerializers.ITEM_STACK, CraftItemStack.asNMSCopy(item.item())));
        out.add(new DataValue<>(ID_ITEM_TRANSFORM, EntityDataSerializers.BYTE, item.transform().protocolId()));
    }

    private static void encodeBlockDisplay(SceneSpec.BlockNode block, List<DataValue<?>> out) {
        encodeDisplayCommon(block.scale(), block.rotation(), block.billboard(), block.viewRange(), block.interpolationTicks(), out);
        out.add(new DataValue<>(ID_BLOCK_STATE, EntityDataSerializers.BLOCK_STATE, ((CraftBlockData) block.blockData()).getState()));
    }

    private static void encodeHitbox(SceneSpec.HitboxNode box, List<DataValue<?>> out) {
        out.add(new DataValue<>(ID_INTERACTION_WIDTH, EntityDataSerializers.FLOAT, box.width()));
        out.add(new DataValue<>(ID_INTERACTION_HEIGHT, EntityDataSerializers.FLOAT, box.height()));
        out.add(new DataValue<>(ID_INTERACTION_RESPONSE, EntityDataSerializers.BOOLEAN, box.responsive()));
    }

    private static void encodeMob(SceneSpec.MobNode mob, List<DataValue<?>> out) {
        byte flags = (byte) ((mob.invisible() ? 0x20 : 0) | (mob.glowing() ? 0x40 : 0));
        out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, flags));
        out.add(new DataValue<>(ID_CUSTOM_NAME, EntityDataSerializers.OPTIONAL_COMPONENT,
                mob.customName() != null ? Optional.of(PaperAdventure.asVanilla(mob.customName())) : Optional.empty()));
        out.add(new DataValue<>(ID_CUSTOM_NAME_VISIBLE, EntityDataSerializers.BOOLEAN, mob.customNameVisible()));
        out.add(new DataValue<>(ID_SILENT, EntityDataSerializers.BOOLEAN, true));
        out.add(new DataValue<>(ID_NO_GRAVITY, EntityDataSerializers.BOOLEAN, true));
    }

    private static ClientboundSetEquipmentPacket buildEquipmentPacket(
            int entityId,
            Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> equipment
    ) {
        List<Pair<EquipmentSlot, ItemStack>> pairs = new ArrayList<>(equipment.size());
        for (var entry : equipment.entrySet()) {
            pairs.add(Pair.of(
                    CraftEquipmentSlot.getNMS(entry.getKey()),
                    CraftItemStack.asNMSCopy(entry.getValue())
            ));
        }
        return new ClientboundSetEquipmentPacket(entityId, pairs);
    }
}

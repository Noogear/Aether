package com.aether.engine.scene;

import com.aether.engine.internal.EngineInternals;
import com.mojang.datafixers.util.Pair;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.CraftEquipmentSlot;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.entity.ItemDisplay;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Paper 26.3 NMS spawn/metadata/move packet encoder for {@link SceneSpec}.
 * Builds {@link ClientboundRotateHeadPacket} natively via Mojang's public {@code STREAM_CODEC}.
 */
final class SceneMetadataCodec {

    private static final DataComponentType<?>[] VISUAL_ITEM_COMPONENTS = {
            DataComponents.DYED_COLOR, DataComponents.TRIM, DataComponents.CUSTOM_MODEL_DATA,
            DataComponents.ITEM_MODEL, DataComponents.EQUIPPABLE, DataComponents.PROFILE,
            DataComponents.BANNER_PATTERNS, DataComponents.BASE_COLOR, DataComponents.POTION_CONTENTS,
            DataComponents.CHARGED_PROJECTILES
    };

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
    static final int ID_DISPLAY_BRIGHTNESS = 16;
    static final int ID_DISPLAY_VIEW_RANGE = 17;
    static final int ID_DISPLAY_SHADOW_RADIUS = 18;
    static final int ID_DISPLAY_SHADOW_STRENGTH = 19;
    static final int ID_DISPLAY_WIDTH = 20;
    static final int ID_DISPLAY_HEIGHT = 21;
    static final int ID_DISPLAY_GLOW_COLOR = 22;

    // TextDisplay (23..27), ItemDisplay (23..24), BlockDisplay (23), Interaction (8..10)
    static final int ID_TEXT_VALUE = 23;
    static final int ID_TEXT_LINE_WIDTH = 24;
    static final int ID_TEXT_BACKGROUND = 25;
    static final int ID_TEXT_OPACITY = 26;
    static final int ID_TEXT_STYLE_FLAGS = 27;
    static final int ID_ITEM_STACK = 23;
    static final int ID_ITEM_TRANSFORM = 24;
    static final int ID_BLOCK_STATE = 23;
    static final int ID_INTERACTION_WIDTH = 8;
    static final int ID_INTERACTION_HEIGHT = 9;
    static final int ID_INTERACTION_RESPONSE = 10;

    private SceneMetadataCodec() {}

    static boolean requiresPerViewerLocale(SceneSpec spec) {
        return switch (spec) {
            case SceneSpec.TextNode text -> containsTranslatable(text.text());
            case SceneSpec.MobNode mob -> containsTranslatable(mob.profile().customName());
            case SceneSpec.MannequinNode m -> containsTranslatable(m.style().customName())
                    || containsTranslatable(m.style().description());
            case SceneSpec.ItemNode ignored -> false;
            case SceneSpec.BlockNode ignored -> false;
            case SceneSpec.HitboxNode ignored -> false;
        };
    }

    static boolean containsTranslatable(@Nullable Component component) {
        if (component == null) return false;
        if (component instanceof TranslatableComponent) return true;
        List<Component> children = component.children();
        for (int i = 0, n = children.size(); i < n; i++) {
            if (containsTranslatable(children.get(i))) return true;
        }
        return false;
    }

    static void appendSpawnPackets(
            int entityId, UUID uuid, double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, SceneSpec spec, List<Packet<? super ClientGamePacketListener>> out
    ) {
        appendSpawnPackets(entityId, uuid, anchorX, anchorY, anchorZ, yaw, pitch, yaw, spec, out);
    }

    static void appendSpawnPackets(
            int entityId, UUID uuid, double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, float headYaw, SceneSpec spec, List<Packet<? super ClientGamePacketListener>> out
    ) {
        Vector3fc offset = spec.localOffset();
        out.add(new ClientboundAddEntityPacket(
                entityId, uuid, anchorX + offset.x(), anchorY + offset.y(), anchorZ + offset.z(),
                pitch, yaw, nmsEntityType(spec), 0, Vec3.ZERO, headYaw
        ));
        out.add(buildMetadataPacket(entityId, spec));
        if (SceneActorCodec.hasHeadRotation(spec)) {
            out.add(buildRotateHeadPacket(entityId, headYaw));
        }
        if (SceneActorCodec.supportsActorExtras(spec)) {
            var scalePkt = SceneActorCodec.buildInitialScalePacket(entityId, spec);
            if (scalePkt != null) out.add(scalePkt);
            var equipment = SceneActorCodec.equipmentOf(spec);
            if (!equipment.isEmpty()) out.add(buildEquipmentPacket(entityId, equipment));
        }
    }

    static void appendMovePackets(
            int entityId, double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, float headYaw, @Nullable VecDelta delta,
            boolean bodyRotChanged, boolean headRotChanged,
            SceneSpec spec, List<Packet<? super ClientGamePacketListener>> out
    ) {
        if (delta != VecDelta.ZERO || bodyRotChanged) {
            out.add(buildStepPacket(entityId, anchorX, anchorY, anchorZ, yaw, pitch, delta, bodyRotChanged, spec.localOffset()));
        }
        if (SceneActorCodec.hasHeadRotation(spec) && (delta == null || headRotChanged)) {
            out.add(buildRotateHeadPacket(entityId, headYaw));
        }
    }

    static Packet<? super ClientGamePacketListener> buildStepPacket(
            int entityId, double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, @Nullable VecDelta delta, boolean rotChanged, Vector3fc localOffset
    ) {
        if (delta == null) {
            return buildMovePacket(entityId, anchorX, anchorY, anchorZ, yaw, pitch, localOffset);
        }
        byte yawByte = Mth.packDegrees(yaw);
        byte pitchByte = Mth.packDegrees(pitch);
        if (delta == VecDelta.ZERO) {
            return new ClientboundMoveEntityPacket.Rot(entityId, yawByte, pitchByte, false);
        }
        return rotChanged
                ? new ClientboundMoveEntityPacket.PosRot(entityId, delta, yawByte, pitchByte, false)
                : new ClientboundMoveEntityPacket.Pos(entityId, delta, false);
    }

    static ClientboundSetEntityDataPacket buildMetadataPacket(int entityId, SceneSpec spec) {
        List<DataValue<?>> values = new ArrayList<>(12);
        switch (spec) {
            case SceneSpec.TextNode text -> encodeTextDisplay(text, values);
            case SceneSpec.ItemNode item -> encodeItemDisplay(item, values);
            case SceneSpec.BlockNode block -> encodeBlockDisplay(block, values);
            case SceneSpec.HitboxNode box -> encodeHitbox(box, values);
            case SceneSpec.MobNode mob -> SceneActorCodec.encodeMob(mob, values);
            case SceneSpec.MannequinNode mannequin -> SceneActorCodec.encodeMannequin(mannequin, values);
        }
        return new ClientboundSetEntityDataPacket(entityId, values);
    }

    static ClientboundTeleportEntityPacket buildMovePacket(
            int entityId, double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, Vector3fc localOffset
    ) {
        Vec3 pos = new Vec3(anchorX + localOffset.x(), anchorY + localOffset.y(), anchorZ + localOffset.z());
        return ClientboundTeleportEntityPacket.teleport(
                entityId, new PositionMoveRotation(pos, Vec3.ZERO, yaw, pitch), Set.of(), false
        );
    }

    /** Builds a head rotation packet via Mojang's native {@code STREAM_CODEC}. */
    static ClientboundRotateHeadPacket buildRotateHeadPacket(int entityId, float yaw) {
        return NativeEntityAccessors.decodeViaPooledBuf(8, buf -> {
            buf.writeVarInt(entityId);
            buf.writeByte(Mth.packDegrees(yaw));
        }, ClientboundRotateHeadPacket.STREAM_CODEC);
    }

    /** Strips non-visual NBT/components (lore, custom_data, enchants) before streaming virtual items/equipment. */
    static ItemStack stripVisualItem(ItemStack source) {
        if (source.isEmpty()) return ItemStack.EMPTY;
        ItemStack copy = new ItemStack(source.typeHolder(), 1, DataComponentPatch.EMPTY);
        for (DataComponentType<?> type : VISUAL_ITEM_COMPONENTS) {
            copyComponent(source, copy, type);
        }
        if (source.hasFoil()) {
            copy.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        }
        return copy;
    }

    private static <T> void copyComponent(ItemStack from, ItemStack to, DataComponentType<T> type) {
        T value = from.get(type);
        if (value != null) to.set(type, value);
    }

    static void appendDisplayStyleExtras(DisplayStyle ds, List<DataValue<?>> out) {
        if (ds.brightness() != null) out.add(new DataValue<>(ID_DISPLAY_BRIGHTNESS, EntityDataSerializers.INT, packBrightness(ds.brightness())));
        if (Float.compare(ds.shadowRadius(), 0.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_SHADOW_RADIUS, EntityDataSerializers.FLOAT, ds.shadowRadius()));
        if (Float.compare(ds.shadowStrength(), 1.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_SHADOW_STRENGTH, EntityDataSerializers.FLOAT, ds.shadowStrength()));
        if (Float.compare(ds.width(), 0.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_WIDTH, EntityDataSerializers.FLOAT, ds.width()));
        if (Float.compare(ds.height(), 0.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_HEIGHT, EntityDataSerializers.FLOAT, ds.height()));
        if (ds.glowColorOverride() != DisplayStyle.NO_GLOW_COLOR) out.add(new DataValue<>(ID_DISPLAY_GLOW_COLOR, EntityDataSerializers.INT, ds.glowColorOverride()));
    }

    static int packBrightness(org.bukkit.entity.Display.@Nullable Brightness b) {
        return b == null ? Display.NO_BRIGHTNESS_OVERRIDE : LightCoordsUtil.pack(b.getBlockLight(), b.getSkyLight());
    }

    static byte textStyleFlags(SceneSpec.TextNode text) {
        SceneSpec.TextStyle s = text.style();
        int flags = (s.shadow() ? Display.TextDisplay.FLAG_SHADOW : 0)
                | (s.seeThrough() ? Display.TextDisplay.FLAG_SEE_THROUGH : 0)
                | (s.defaultBackground() ? Display.TextDisplay.FLAG_USE_DEFAULT_BACKGROUND : 0);
        if (s.alignment() == org.bukkit.entity.TextDisplay.TextAlignment.LEFT) flags |= Display.TextDisplay.FLAG_ALIGN_LEFT;
        else if (s.alignment() == org.bukkit.entity.TextDisplay.TextAlignment.RIGHT) flags |= Display.TextDisplay.FLAG_ALIGN_RIGHT;
        return (byte) flags;
    }

    static byte billboardId(org.bukkit.entity.Display.Billboard billboard) {
        return switch (billboard) {
            case FIXED -> 0;
            case VERTICAL -> 1;
            case HORIZONTAL -> 2;
            case CENTER -> 3;
        };
    }

    static byte itemTransformId(ItemDisplay.ItemDisplayTransform transform) {
        return switch (transform) {
            case NONE -> 0;
            case THIRDPERSON_LEFTHAND -> 1;
            case THIRDPERSON_RIGHTHAND -> 2;
            case FIRSTPERSON_LEFTHAND -> 3;
            case FIRSTPERSON_RIGHTHAND -> 4;
            case HEAD -> 5;
            case GUI -> 6;
            case GROUND -> 7;
            case FIXED -> 8;
        };
    }

    private static EntityType<?> nmsEntityType(SceneSpec spec) {
        return switch (spec) {
            case SceneSpec.TextNode ignored -> EntityTypes.TEXT_DISPLAY;
            case SceneSpec.ItemNode ignored -> EntityTypes.ITEM_DISPLAY;
            case SceneSpec.BlockNode ignored -> EntityTypes.BLOCK_DISPLAY;
            case SceneSpec.HitboxNode ignored -> EntityTypes.INTERACTION;
            case SceneSpec.MobNode mob -> resolveNmsMob(mob.entityType());
            case SceneSpec.MannequinNode ignored -> EntityTypes.MANNEQUIN;
        };
    }

    private static EntityType<?> resolveNmsMob(org.bukkit.entity.EntityType bukkitType) {
        EntityType<?> resolved = EngineInternals.nmsEntityType(bukkitType);
        return resolved != null ? resolved : EntityTypes.ARMOR_STAND;
    }

    private static void encodeDisplayCommon(SceneSpec.DisplayTransform t, DisplayStyle ds, List<DataValue<?>> out) {
        int transformInterp = Math.max(0, t.interpolationTicks());
        int posRotInterp = Math.max(0, t.posRotInterpolationTicks());
        if (ds.glowing()) out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, ActorAppearance.ENTITY_FLAG_GLOWING));
        out.add(new DataValue<>(ID_DISPLAY_INTERP_START, EntityDataSerializers.INT, ds.interpolationDelay()));
        out.add(new DataValue<>(ID_DISPLAY_INTERP_DURATION, EntityDataSerializers.INT, transformInterp));
        out.add(new DataValue<>(ID_DISPLAY_POS_ROT_DURATION, EntityDataSerializers.INT, posRotInterp));
        out.add(new DataValue<>(ID_DISPLAY_TRANSLATION, EntityDataSerializers.VECTOR3, t.translation()));
        out.add(new DataValue<>(ID_DISPLAY_SCALE, EntityDataSerializers.VECTOR3, t.scale()));
        out.add(new DataValue<>(ID_DISPLAY_LEFT_ROT, EntityDataSerializers.QUATERNION, t.rotation()));
        out.add(new DataValue<>(ID_DISPLAY_BILLBOARD, EntityDataSerializers.BYTE, billboardId(t.billboard())));
        out.add(new DataValue<>(ID_DISPLAY_VIEW_RANGE, EntityDataSerializers.FLOAT, t.viewRange()));
        if (ds.hasCustomVisuals()) appendDisplayStyleExtras(ds, out);
    }

    private static void encodeTextDisplay(SceneSpec.TextNode text, List<DataValue<?>> out) {
        encodeDisplayCommon(text.transform(), text.displayStyle(), out);
        out.add(new DataValue<>(ID_TEXT_VALUE, EntityDataSerializers.COMPONENT, PaperAdventure.asVanilla(text.text())));
        out.add(new DataValue<>(ID_TEXT_LINE_WIDTH, EntityDataSerializers.INT, text.style().lineWidth()));
        out.add(new DataValue<>(ID_TEXT_BACKGROUND, EntityDataSerializers.INT, text.style().backgroundArgb()));
        if (text.style().textOpacity() != SceneSpec.TextStyle.DEFAULT_OPACITY) out.add(new DataValue<>(ID_TEXT_OPACITY, EntityDataSerializers.BYTE, text.style().textOpacity()));
        out.add(new DataValue<>(ID_TEXT_STYLE_FLAGS, EntityDataSerializers.BYTE, textStyleFlags(text)));
    }

    private static void encodeItemDisplay(SceneSpec.ItemNode item, List<DataValue<?>> out) {
        encodeDisplayCommon(item.transform(), item.displayStyle(), out);
        out.add(new DataValue<>(ID_ITEM_STACK, EntityDataSerializers.ITEM_STACK,
                stripVisualItem(EngineInternals.unwrapNmsItem(item.item()))));
        out.add(new DataValue<>(ID_ITEM_TRANSFORM, EntityDataSerializers.BYTE, itemTransformId(item.displayTransform())));
    }

    private static void encodeBlockDisplay(SceneSpec.BlockNode block, List<DataValue<?>> out) {
        encodeDisplayCommon(block.transform(), block.displayStyle(), out);
        out.add(new DataValue<>(ID_BLOCK_STATE, EntityDataSerializers.BLOCK_STATE, ((CraftBlockData) block.blockData()).getState()));
    }

    private static void encodeHitbox(SceneSpec.HitboxNode box, List<DataValue<?>> out) {
        out.add(new DataValue<>(ID_INTERACTION_WIDTH, EntityDataSerializers.FLOAT, box.width()));
        out.add(new DataValue<>(ID_INTERACTION_HEIGHT, EntityDataSerializers.FLOAT, box.height()));
        out.add(new DataValue<>(ID_INTERACTION_RESPONSE, EntityDataSerializers.BOOLEAN, box.responsive()));
    }

    private static ClientboundSetEquipmentPacket buildEquipmentPacket(
            int entityId, Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> equipment
    ) {
        List<Pair<EquipmentSlot, ItemStack>> pairs = new ArrayList<>(equipment.size());
        for (var entry : equipment.entrySet()) {
            pairs.add(Pair.of(
                    CraftEquipmentSlot.getNMS(entry.getKey()),
                    stripVisualItem(EngineInternals.unwrapNmsItem(entry.getValue()))
            ));
        }
        return new ClientboundSetEquipmentPacket(entityId, pairs);
    }
}

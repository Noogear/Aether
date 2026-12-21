package com.aether.engine.scene;

import com.aether.engine.internal.EngineInternals;
import com.mojang.datafixers.util.Pair;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.CraftEquipmentSlot;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.aether.engine.scene.SceneMetadataCodec.*;

/**
 * Package-private differential metadata &amp; equipment encoder for {@link ManagedScene#updateNode}.
 * Emits only modified {@code SynchedEntityData} entries so text/item updates never reset Display interpolations.
 */
final class SceneMetadataDiff {

    private static final DataComponentType<?>[] VISUAL_ITEM_COMPONENTS = {
            DataComponents.DYED_COLOR, DataComponents.TRIM, DataComponents.CUSTOM_MODEL_DATA,
            DataComponents.ITEM_MODEL, DataComponents.EQUIPPABLE, DataComponents.PROFILE,
            DataComponents.BANNER_PATTERNS, DataComponents.BASE_COLOR, DataComponents.POTION_CONTENTS,
            DataComponents.CHARGED_PROJECTILES
    };

    private SceneMetadataDiff() {}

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

    static @Nullable List<Packet<? super ClientGamePacketListener>> buildNodeDiffBatch(
            int entityId, double x, double y, double z, float yaw, float pitch, float headYaw, SceneSpec prev, SceneSpec next
    ) {
        ClientboundSetEntityDataPacket metaDiff = buildMetadataDiffPacket(entityId, prev, next);
        var scaleDiff = SceneActorCodec.buildScaleDiffPacket(entityId, prev, next);
        ClientboundSetEquipmentPacket equipDiff = SceneActorCodec.supportsActorExtras(next)
                ? buildEquipmentDiffPacket(entityId, SceneActorCodec.equipmentOf(prev), SceneActorCodec.equipmentOf(next))
                : null;
        boolean moved = !prev.localOffset().equals(next.localOffset());
        if (!moved && metaDiff == null && scaleDiff == null && equipDiff == null) return null;
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(4);
        if (moved) SceneMetadataCodec.appendMovePackets(entityId, x, y, z, yaw, pitch, headYaw, null, true, true, next, batch);
        if (metaDiff != null) batch.add(metaDiff);
        if (scaleDiff != null) batch.add(scaleDiff);
        if (equipDiff != null) batch.add(equipDiff);
        return batch;
    }

    static boolean textReferenceChanged(SceneSpec prev, SceneSpec next) {
        return switch (next) {
            case SceneSpec.TextNode t -> ((SceneSpec.TextNode) prev).text() != t.text();
            case SceneSpec.MobNode m -> ((SceneSpec.MobNode) prev).profile().customName() != m.profile().customName();
            case SceneSpec.MannequinNode q -> {
                var ps = ((SceneSpec.MannequinNode) prev).style();
                var ns = q.style();
                yield ps.customName() != ns.customName() || ps.description() != ns.description();
            }
            case SceneSpec.ItemNode ignored -> false;
            case SceneSpec.BlockNode ignored -> false;
            case SceneSpec.HitboxNode ignored -> false;
        };
    }

    static boolean containsMetadataPacket(List<Packet<? super ClientGamePacketListener>> batch) {
        for (int i = 0, n = batch.size(); i < n; i++) {
            if (batch.get(i) instanceof ClientboundSetEntityDataPacket) return true;
        }
        return false;
    }

    static List<Packet<? super ClientGamePacketListener>> buildActionBatch(int entityId, List<SceneAction> actions) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(actions.size());
        for (int i = 0, n = actions.size(); i < n; i++) {
            batch.add(NativeEntityAccessors.buildActionPacket(entityId, Objects.requireNonNull(actions.get(i), "action")));
        }
        return batch;
    }

    static @Nullable List<Packet<? super ClientGamePacketListener>> appendActions(
            int entityId,
            @Nullable List<Packet<? super ClientGamePacketListener>> diffBatch,
            SceneAction[] actions
    ) {
        if (actions.length == 0) return diffBatch;
        List<Packet<? super ClientGamePacketListener>> out = diffBatch != null ? diffBatch : new ArrayList<>(actions.length);
        for (int i = 0; i < actions.length; i++) {
            out.add(NativeEntityAccessors.buildActionPacket(entityId, Objects.requireNonNull(actions[i], "action")));
        }
        return out;
    }

    static void validateSameNodeType(SceneSpec prev, SceneSpec next) {
        if (prev.getClass() != next.getClass()) {
            throw new IllegalArgumentException("Cannot change node type from " + prev.getClass().getSimpleName());
        }
        if (prev instanceof SceneSpec.MobNode pm && next instanceof SceneSpec.MobNode nm && pm.entityType() != nm.entityType()) {
            throw new IllegalArgumentException("Cannot change MobNode EntityType from " + pm.entityType() + " to " + nm.entityType());
        }
    }

    static @Nullable ClientboundSetEntityDataPacket buildMetadataDiffPacket(
            int entityId,
            SceneSpec prev,
            SceneSpec next
    ) {
        List<DataValue<?>> diff = new ArrayList<>(6);
        switch (next) {
            case SceneSpec.TextNode nextText -> diffTextDisplay((SceneSpec.TextNode) prev, nextText, diff);
            case SceneSpec.ItemNode nextItem -> diffItemDisplay((SceneSpec.ItemNode) prev, nextItem, diff);
            case SceneSpec.BlockNode nextBlock -> diffBlockDisplay((SceneSpec.BlockNode) prev, nextBlock, diff);
            case SceneSpec.HitboxNode nextBox -> diffHitbox((SceneSpec.HitboxNode) prev, nextBox, diff);
            case SceneSpec.MobNode nextMob -> SceneActorCodec.diffMob((SceneSpec.MobNode) prev, nextMob, diff);
            case SceneSpec.MannequinNode nextM -> SceneActorCodec.diffMannequin((SceneSpec.MannequinNode) prev, nextM, diff);
        }
        return diff.isEmpty() ? null : new ClientboundSetEntityDataPacket(entityId, diff);
    }

    static @Nullable ClientboundSetEquipmentPacket buildEquipmentDiffPacket(
            int entityId,
            Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> prev,
            Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> next
    ) {
        if (prev == next || (prev.isEmpty() && next.isEmpty())) return null;
        EnumSet<org.bukkit.inventory.EquipmentSlot> touched = EnumSet.noneOf(org.bukkit.inventory.EquipmentSlot.class);
        touched.addAll(prev.keySet());
        touched.addAll(next.keySet());

        List<Pair<EquipmentSlot, ItemStack>> pairs = new ArrayList<>(touched.size());
        for (org.bukkit.inventory.EquipmentSlot slot : touched) {
            org.bukkit.inventory.ItemStack oldItem = prev.get(slot);
            org.bukkit.inventory.ItemStack newItem = next.get(slot);
            if (sameItem(oldItem, newItem)) {
                continue;
            }
            ItemStack nms = (newItem == null || newItem.isEmpty())
                    ? ItemStack.EMPTY
                    : stripVisualItem(EngineInternals.unwrapNmsItem(newItem));
            pairs.add(Pair.of(CraftEquipmentSlot.getNMS(slot), nms));
        }
        return pairs.isEmpty() ? null : new ClientboundSetEquipmentPacket(entityId, pairs);
    }

    static void appendDisplayStyleExtras(DisplayStyle ds, List<DataValue<?>> out) {
        if (ds.brightness() != null) out.add(new DataValue<>(ID_DISPLAY_BRIGHTNESS, EntityDataSerializers.INT, packBrightness(ds.brightness())));
        if (Float.compare(ds.shadowRadius(), 0.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_SHADOW_RADIUS, EntityDataSerializers.FLOAT, ds.shadowRadius()));
        if (Float.compare(ds.shadowStrength(), 1.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_SHADOW_STRENGTH, EntityDataSerializers.FLOAT, ds.shadowStrength()));
        if (Float.compare(ds.width(), 0.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_WIDTH, EntityDataSerializers.FLOAT, ds.width()));
        if (Float.compare(ds.height(), 0.0F) != 0) out.add(new DataValue<>(ID_DISPLAY_HEIGHT, EntityDataSerializers.FLOAT, ds.height()));
        if (ds.glowColorOverride() != DisplayStyle.NO_GLOW_COLOR) out.add(new DataValue<>(ID_DISPLAY_GLOW_COLOR, EntityDataSerializers.INT, ds.glowColorOverride()));
    }

    private static int packBrightness(org.bukkit.entity.Display.@Nullable Brightness b) {
        return b == null ? Display.NO_BRIGHTNESS_OVERRIDE : LightCoordsUtil.pack(b.getBlockLight(), b.getSkyLight());
    }

    private static void diffDisplayCommon(
            SceneSpec.DisplayTransform prev, SceneSpec.DisplayTransform next,
            DisplayStyle prevStyle, DisplayStyle nextStyle, List<DataValue<?>> out
    ) {
        boolean delayChanged = prevStyle.interpolationDelay() != nextStyle.interpolationDelay();
        if (prev != next) {
            diffDisplayTransform(prev, next, nextStyle.interpolationDelay(), delayChanged, out);
        } else if (delayChanged) {
            out.add(new DataValue<>(ID_DISPLAY_INTERP_START, EntityDataSerializers.INT, nextStyle.interpolationDelay()));
        }
        diffDisplayStyle(prevStyle, nextStyle, out);
    }

    private static void diffDisplayTransform(
            SceneSpec.DisplayTransform prev, SceneSpec.DisplayTransform next,
            int nextDelay, boolean delayChanged, List<DataValue<?>> out
    ) {
        boolean transChanged = !prev.translation().equals(next.translation());
        boolean scaleChanged = !prev.scale().equals(next.scale());
        boolean rotChanged = !prev.rotation().equals(next.rotation());
        int prevT = Math.max(0, prev.interpolationTicks()), nextT = Math.max(0, next.interpolationTicks());
        int prevP = Math.max(0, prev.posRotInterpolationTicks()), nextP = Math.max(0, next.posRotInterpolationTicks());
        if (transChanged || scaleChanged || rotChanged || delayChanged) {
            out.add(new DataValue<>(ID_DISPLAY_INTERP_START, EntityDataSerializers.INT, nextDelay));
        }
        if (prevT != nextT) out.add(new DataValue<>(ID_DISPLAY_INTERP_DURATION, EntityDataSerializers.INT, nextT));
        if (prevP != nextP) out.add(new DataValue<>(ID_DISPLAY_POS_ROT_DURATION, EntityDataSerializers.INT, nextP));
        if (transChanged) out.add(new DataValue<>(ID_DISPLAY_TRANSLATION, EntityDataSerializers.VECTOR3, next.translation()));
        if (scaleChanged) out.add(new DataValue<>(ID_DISPLAY_SCALE, EntityDataSerializers.VECTOR3, next.scale()));
        if (rotChanged) out.add(new DataValue<>(ID_DISPLAY_LEFT_ROT, EntityDataSerializers.QUATERNION, next.rotation()));
        if (prev.billboard() != next.billboard()) out.add(new DataValue<>(ID_DISPLAY_BILLBOARD, EntityDataSerializers.BYTE, billboardId(next.billboard())));
        if (Float.compare(prev.viewRange(), next.viewRange()) != 0) out.add(new DataValue<>(ID_DISPLAY_VIEW_RANGE, EntityDataSerializers.FLOAT, next.viewRange()));
    }

    private static void diffDisplayStyle(DisplayStyle prev, DisplayStyle next, List<DataValue<?>> out) {
        if (prev == next) return;
        if (prev.glowing() != next.glowing()) {
            out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, next.glowing() ? ActorAppearance.ENTITY_FLAG_GLOWING : (byte) 0));
        }
        if (!Objects.equals(prev.brightness(), next.brightness())) {
            out.add(new DataValue<>(ID_DISPLAY_BRIGHTNESS, EntityDataSerializers.INT, packBrightness(next.brightness())));
        }
        if (Float.compare(prev.shadowRadius(), next.shadowRadius()) != 0) out.add(new DataValue<>(ID_DISPLAY_SHADOW_RADIUS, EntityDataSerializers.FLOAT, next.shadowRadius()));
        if (Float.compare(prev.shadowStrength(), next.shadowStrength()) != 0) out.add(new DataValue<>(ID_DISPLAY_SHADOW_STRENGTH, EntityDataSerializers.FLOAT, next.shadowStrength()));
        if (Float.compare(prev.width(), next.width()) != 0) out.add(new DataValue<>(ID_DISPLAY_WIDTH, EntityDataSerializers.FLOAT, next.width()));
        if (Float.compare(prev.height(), next.height()) != 0) out.add(new DataValue<>(ID_DISPLAY_HEIGHT, EntityDataSerializers.FLOAT, next.height()));
        if (prev.glowColorOverride() != next.glowColorOverride()) out.add(new DataValue<>(ID_DISPLAY_GLOW_COLOR, EntityDataSerializers.INT, next.glowColorOverride()));
    }

    private static void diffTextDisplay(SceneSpec.TextNode prev, SceneSpec.TextNode next, List<DataValue<?>> out) {
        diffDisplayCommon(prev.transform(), next.transform(), prev.displayStyle(), next.displayStyle(), out);
        if (!Objects.equals(prev.text(), next.text())) {
            out.add(new DataValue<>(ID_TEXT_VALUE, EntityDataSerializers.COMPONENT, PaperAdventure.asVanilla(next.text())));
        }
        if (prev.style().lineWidth() != next.style().lineWidth()) {
            out.add(new DataValue<>(ID_TEXT_LINE_WIDTH, EntityDataSerializers.INT, next.style().lineWidth()));
        }
        if (prev.style().backgroundArgb() != next.style().backgroundArgb()) {
            out.add(new DataValue<>(ID_TEXT_BACKGROUND, EntityDataSerializers.INT, next.style().backgroundArgb()));
        }
        if (prev.style().textOpacity() != next.style().textOpacity()) {
            out.add(new DataValue<>(ID_TEXT_OPACITY, EntityDataSerializers.BYTE, next.style().textOpacity()));
        }
        byte nextFlags = textStyleFlags(next);
        if (textStyleFlags(prev) != nextFlags) {
            out.add(new DataValue<>(ID_TEXT_STYLE_FLAGS, EntityDataSerializers.BYTE, nextFlags));
        }
    }

    private static void diffItemDisplay(SceneSpec.ItemNode prev, SceneSpec.ItemNode next, List<DataValue<?>> out) {
        diffDisplayCommon(prev.transform(), next.transform(), prev.displayStyle(), next.displayStyle(), out);
        if (!sameItem(prev.item(), next.item())) {
            out.add(new DataValue<>(ID_ITEM_STACK, EntityDataSerializers.ITEM_STACK,
                    stripVisualItem(EngineInternals.unwrapNmsItem(next.item()))));
        }
        if (prev.displayTransform() != next.displayTransform()) {
            out.add(new DataValue<>(ID_ITEM_TRANSFORM, EntityDataSerializers.BYTE, itemTransformId(next.displayTransform())));
        }
    }

    private static void diffBlockDisplay(SceneSpec.BlockNode prev, SceneSpec.BlockNode next, List<DataValue<?>> out) {
        diffDisplayCommon(prev.transform(), next.transform(), prev.displayStyle(), next.displayStyle(), out);
        if (!Objects.equals(prev.blockData(), next.blockData())) {
            out.add(new DataValue<>(ID_BLOCK_STATE, EntityDataSerializers.BLOCK_STATE, ((CraftBlockData) next.blockData()).getState()));
        }
    }

    private static void diffHitbox(SceneSpec.HitboxNode prev, SceneSpec.HitboxNode next, List<DataValue<?>> out) {
        if (Float.compare(prev.width(), next.width()) != 0) {
            out.add(new DataValue<>(ID_INTERACTION_WIDTH, EntityDataSerializers.FLOAT, next.width()));
        }
        if (Float.compare(prev.height(), next.height()) != 0) {
            out.add(new DataValue<>(ID_INTERACTION_HEIGHT, EntityDataSerializers.FLOAT, next.height()));
        }
        if (prev.responsive() != next.responsive()) {
            out.add(new DataValue<>(ID_INTERACTION_RESPONSE, EntityDataSerializers.BOOLEAN, next.responsive()));
        }
    }

    private static boolean sameItem(
            org.bukkit.inventory.@Nullable ItemStack a,
            org.bukkit.inventory.@Nullable ItemStack b
    ) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        // stripVisualItem always forces count = 1, so only visual/component similarity matters
        return a.isSimilar(b);
    }
}

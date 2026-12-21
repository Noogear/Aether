package com.aether.engine.scene;

import com.mojang.datafixers.util.Pair;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.CraftEquipmentSlot;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.joml.Quaternionfc;
import org.joml.Vector3fc;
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
            case SceneSpec.MobNode nextMob -> diffMob((SceneSpec.MobNode) prev, nextMob, diff);
        }
        return diff.isEmpty() ? null : new ClientboundSetEntityDataPacket(entityId, diff);
    }

    static @Nullable ClientboundSetEquipmentPacket buildEquipmentDiffPacket(
            int entityId,
            Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> prev,
            Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> next
    ) {
        if (prev.isEmpty() && next.isEmpty()) {
            return null;
        }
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
                    : stripVisualItem(CraftItemStack.asNMSCopy(newItem));
            pairs.add(Pair.of(CraftEquipmentSlot.getNMS(slot), nms));
        }
        return pairs.isEmpty() ? null : new ClientboundSetEquipmentPacket(entityId, pairs);
    }

    private static void diffDisplayCommon(
            Vector3fc prevScale, Vector3fc nextScale,
            Quaternionfc prevRot, Quaternionfc nextRot,
            SceneSpec.Billboard prevBillboard, SceneSpec.Billboard nextBillboard,
            float prevViewRange, float nextViewRange,
            int prevInterp, int nextInterp,
            List<DataValue<?>> out
    ) {
        boolean scaleChanged = !prevScale.equals(nextScale);
        boolean rotChanged = !prevRot.equals(nextRot);
        int clampedPrev = Math.max(0, prevInterp);
        int clampedNext = Math.max(0, nextInterp);
        if (scaleChanged || rotChanged) {
            out.add(new DataValue<>(ID_DISPLAY_INTERP_START, EntityDataSerializers.INT, 0));
        }
        if (clampedPrev != clampedNext) {
            out.add(new DataValue<>(ID_DISPLAY_INTERP_DURATION, EntityDataSerializers.INT, clampedNext));
            out.add(new DataValue<>(ID_DISPLAY_POS_ROT_DURATION, EntityDataSerializers.INT, clampedNext));
        }
        if (scaleChanged) {
            out.add(new DataValue<>(ID_DISPLAY_SCALE, EntityDataSerializers.VECTOR3, nextScale));
        }
        if (rotChanged) {
            out.add(new DataValue<>(ID_DISPLAY_LEFT_ROT, EntityDataSerializers.QUATERNION, nextRot));
        }
        if (prevBillboard != nextBillboard) {
            out.add(new DataValue<>(ID_DISPLAY_BILLBOARD, EntityDataSerializers.BYTE, nextBillboard.protocolId()));
        }
        if (Float.compare(prevViewRange, nextViewRange) != 0) {
            out.add(new DataValue<>(ID_DISPLAY_VIEW_RANGE, EntityDataSerializers.FLOAT, nextViewRange));
        }
    }

    private static void diffTextDisplay(SceneSpec.TextNode prev, SceneSpec.TextNode next, List<DataValue<?>> out) {
        diffDisplayCommon(
                prev.scale(), next.scale(), SceneSpec.IDENTITY_QUAT, SceneSpec.IDENTITY_QUAT,
                prev.billboard(), next.billboard(), prev.viewRange(), next.viewRange(),
                prev.interpolationTicks(), next.interpolationTicks(), out
        );
        if (!Objects.equals(prev.text(), next.text())) {
            out.add(new DataValue<>(ID_TEXT_VALUE, EntityDataSerializers.COMPONENT, PaperAdventure.asVanilla(next.text())));
        }
        if (prev.lineWidth() != next.lineWidth()) {
            out.add(new DataValue<>(ID_TEXT_LINE_WIDTH, EntityDataSerializers.INT, next.lineWidth()));
        }
        if (prev.backgroundArgb() != next.backgroundArgb()) {
            out.add(new DataValue<>(ID_TEXT_BACKGROUND, EntityDataSerializers.INT, next.backgroundArgb()));
        }
        byte nextFlags = textStyleFlags(next);
        if (textStyleFlags(prev) != nextFlags) {
            out.add(new DataValue<>(ID_TEXT_STYLE_FLAGS, EntityDataSerializers.BYTE, nextFlags));
        }
    }

    private static void diffItemDisplay(SceneSpec.ItemNode prev, SceneSpec.ItemNode next, List<DataValue<?>> out) {
        diffDisplayCommon(
                prev.scale(), next.scale(), prev.rotation(), next.rotation(),
                prev.billboard(), next.billboard(), prev.viewRange(), next.viewRange(),
                prev.interpolationTicks(), next.interpolationTicks(), out
        );
        if (!sameItem(prev.item(), next.item())) {
            out.add(new DataValue<>(ID_ITEM_STACK, EntityDataSerializers.ITEM_STACK,
                    stripVisualItem(CraftItemStack.asNMSCopy(next.item()))));
        }
        if (prev.transform() != next.transform()) {
            out.add(new DataValue<>(ID_ITEM_TRANSFORM, EntityDataSerializers.BYTE, next.transform().protocolId()));
        }
    }

    private static void diffBlockDisplay(SceneSpec.BlockNode prev, SceneSpec.BlockNode next, List<DataValue<?>> out) {
        diffDisplayCommon(
                prev.scale(), next.scale(), prev.rotation(), next.rotation(),
                prev.billboard(), next.billboard(), prev.viewRange(), next.viewRange(),
                prev.interpolationTicks(), next.interpolationTicks(), out
        );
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

    private static void diffMob(SceneSpec.MobNode prev, SceneSpec.MobNode next, List<DataValue<?>> out) {
        byte nextFlags = mobFlags(next);
        if (mobFlags(prev) != nextFlags) {
            out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, nextFlags));
        }
        if (!Objects.equals(prev.customName(), next.customName())) {
            out.add(new DataValue<>(ID_CUSTOM_NAME, EntityDataSerializers.OPTIONAL_COMPONENT,
                    next.customName() != null ? Optional.of(PaperAdventure.asVanilla(next.customName())) : Optional.empty()));
        }
        if (prev.customNameVisible() != next.customNameVisible()) {
            out.add(new DataValue<>(ID_CUSTOM_NAME_VISIBLE, EntityDataSerializers.BOOLEAN, next.customNameVisible()));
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

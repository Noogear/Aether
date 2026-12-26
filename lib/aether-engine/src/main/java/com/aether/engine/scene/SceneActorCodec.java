package com.aether.engine.scene;

import com.aether.engine.scene.ActorAppearance.ArmorStandRig;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.ActorAppearance.MobProfile;
import io.papermc.paper.adventure.PaperAdventure;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.aether.engine.internal.EngineInternals.toNmsPose;
import static com.aether.engine.scene.NativeEntityAccessors.*;
import static com.aether.engine.scene.SceneMetadataCodec.ID_CUSTOM_NAME;
import static com.aether.engine.scene.SceneMetadataCodec.ID_CUSTOM_NAME_VISIBLE;
import static com.aether.engine.scene.SceneMetadataCodec.ID_NO_GRAVITY;
import static com.aether.engine.scene.SceneMetadataCodec.ID_SILENT;

/**
 * Package-private encoder and differential patcher for {@link SceneSpec.MobNode} and
 * {@link SceneSpec.MannequinNode}. Avoids {@code AdventureComponent.deepConverted()} on diff paths
 * and allocates zero patch maps when updating pose/rig-only mobs.
 */
final class SceneActorCodec {

    private SceneActorCodec() {}

    /** ArmorStand ignores RotateHead packets on the client (head rotation uses DATA_HEAD_POSE). */
    static boolean hasHeadRotation(SceneSpec spec) {
        return spec instanceof SceneSpec.MannequinNode
                || (spec instanceof SceneSpec.MobNode mob && mob.entityType() != EntityType.ARMOR_STAND);
    }

    /** True for virtual actor nodes supporting Attributes.SCALE and SetEquipment packets. */
    static boolean supportsActorExtras(SceneSpec spec) {
        return spec instanceof SceneSpec.MobNode || spec instanceof SceneSpec.MannequinNode;
    }

    static Map<EquipmentSlot, ItemStack> equipmentOf(SceneSpec spec) {
        return switch (spec) {
            case SceneSpec.MobNode mob -> mob.equipment();
            case SceneSpec.MannequinNode mannequin -> mannequin.equipment();
            default -> Map.of();
        };
    }

    static double scaleOf(SceneSpec spec) {
        return switch (spec) {
            case SceneSpec.MobNode mob -> mob.profile().scale();
            case SceneSpec.MannequinNode mannequin -> mannequin.style().scale();
            default -> 1.0D;
        };
    }

    static @Nullable ClientboundUpdateAttributesPacket buildInitialScalePacket(int entityId, SceneSpec spec) {
        double scale = scaleOf(spec);
        return Double.compare(scale, 1.0D) == 0 ? null : buildScalePacket(entityId, scale);
    }

    static @Nullable ClientboundUpdateAttributesPacket buildScaleDiffPacket(int entityId, SceneSpec prev, SceneSpec next) {
        double nextScale = scaleOf(next);
        return Double.compare(scaleOf(prev), nextScale) == 0 ? null : buildScalePacket(entityId, nextScale);
    }

    static void encodeMob(SceneSpec.MobNode mob, List<DataValue<?>> out) {
        Int2ObjectLinkedOpenHashMap<DataValue<?>> merged = new Int2ObjectLinkedOpenHashMap<>(16);
        putPatch(merged, mob.baseState());
        putPatch(merged, mob.stateOverlay());
        applyMobProfile(merged, mob.profile());
        if (mob.profile().armorStandRig() != null) applyArmorStandRig(merged, mob.profile().armorStandRig());
        for (DataValue<?> value : merged.values()) out.add(value);
    }

    static void diffMob(SceneSpec.MobNode prev, SceneSpec.MobNode next, List<DataValue<?>> out) {
        byte prevPatchFlags = diffPatches(prev, next, out);
        byte nextPatchFlags = resolvePatchFlags(next);
        diffMobProfile(prev.profile(), next.profile(), prevPatchFlags, nextPatchFlags, out);
        diffArmorStandRig(prev.profile().armorStandRig(), next.profile().armorStandRig(), out);
    }

    static void encodeMannequin(SceneSpec.MannequinNode node, List<DataValue<?>> out) {
        MannequinStyle s = node.style();
        out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, s.entityFlags()));
        out.add(new DataValue<>(ID_CUSTOM_NAME, EntityDataSerializers.OPTIONAL_COMPONENT,
                s.customName() != null ? Optional.of(PaperAdventure.asVanilla(s.customName())) : Optional.empty()));
        out.add(new DataValue<>(ID_CUSTOM_NAME_VISIBLE, EntityDataSerializers.BOOLEAN, s.customNameVisible()));
        out.add(new DataValue<>(ID_SILENT, EntityDataSerializers.BOOLEAN, true));
        out.add(new DataValue<>(ID_NO_GRAVITY, EntityDataSerializers.BOOLEAN, true));
        if (s.pose() != null) out.add(new DataValue<>(ID_POSE, EntityDataSerializers.POSE, toNmsPose(s.pose())));
        if (s.livingFlags() != 0) out.add(new DataValue<>(ID_LIVING_FLAGS, EntityDataSerializers.BYTE, s.livingFlags()));
        out.add(new DataValue<>(ID_AVATAR_MAIN_HAND, EntityDataSerializers.HUMANOID_ARM, toNmsArm(s.leftHanded())));
        out.add(new DataValue<>(ID_AVATAR_SKIN_LAYERS, EntityDataSerializers.BYTE, s.skinLayers()));
        out.add(new DataValue<>(ID_MANNEQUIN_PROFILE, EntityDataSerializers.RESOLVABLE_PROFILE, toNmsProfile(node.skin())));
        out.add(new DataValue<>(ID_MANNEQUIN_IMMOVABLE, EntityDataSerializers.BOOLEAN, s.immovable()));
        out.add(new DataValue<>(ID_MANNEQUIN_DESCRIPTION, EntityDataSerializers.OPTIONAL_COMPONENT,
                (!s.hideDescription() && s.description() != null)
                        ? Optional.of(PaperAdventure.asVanilla(s.description())) : Optional.empty()));
    }

    static void diffMannequin(SceneSpec.MannequinNode prev, SceneSpec.MannequinNode next, List<DataValue<?>> out) {
        MannequinStyle ps = prev.style(), ns = next.style();
        if (ps.entityFlags() != ns.entityFlags()) out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, ns.entityFlags()));
        if (!Objects.equals(ps.customName(), ns.customName())) {
            out.add(new DataValue<>(ID_CUSTOM_NAME, EntityDataSerializers.OPTIONAL_COMPONENT,
                    ns.customName() != null ? Optional.of(PaperAdventure.asVanilla(ns.customName())) : Optional.empty()));
        }
        if (ps.customNameVisible() != ns.customNameVisible()) {
            out.add(new DataValue<>(ID_CUSTOM_NAME_VISIBLE, EntityDataSerializers.BOOLEAN, ns.customNameVisible()));
        }
        if (!Objects.equals(ps.pose(), ns.pose()) && ns.pose() != null) {
            out.add(new DataValue<>(ID_POSE, EntityDataSerializers.POSE, toNmsPose(ns.pose())));
        }
        if (ps.livingFlags() != ns.livingFlags()) out.add(new DataValue<>(ID_LIVING_FLAGS, EntityDataSerializers.BYTE, ns.livingFlags()));
        diffMannequinSpecific(prev, next, ps, ns, out);
    }

    private static byte diffPatches(SceneSpec.MobNode prev, SceneSpec.MobNode next, List<DataValue<?>> out) {
        boolean hasPrev = prev.baseState() != null || prev.stateOverlay() != null;
        boolean hasNext = next.baseState() != null || next.stateOverlay() != null;
        if (!hasPrev && !hasNext) return 0;
        int prevOwned = profileOwnedMask(prev.profile(), prev.profile());
        int nextOwned = profileOwnedMask(prev.profile(), next.profile());
        if (prev.baseState() == next.baseState() && prev.stateOverlay() == next.stateOverlay() && prevOwned == nextOwned) {
            return resolvePatchFlags(prev);
        }
        Int2ObjectLinkedOpenHashMap<DataValue<?>> oldMap = buildPatchOnlyMap(prev);
        Int2ObjectLinkedOpenHashMap<DataValue<?>> newMap = buildPatchOnlyMap(next);
        appendUpdatedPatchEntries(oldMap, newMap, nextOwned, out);
        appendRestoredPatchEntries(oldMap, newMap, next, prev, nextOwned, out);
        return readByteFlag(oldMap.get(ID_ENTITY_FLAGS));
    }

    private static void appendUpdatedPatchEntries(
            Int2ObjectLinkedOpenHashMap<DataValue<?>> oldMap,
            Int2ObjectLinkedOpenHashMap<DataValue<?>> newMap,
            int ownedMask, List<DataValue<?>> out
    ) {
        for (Int2ObjectMap.Entry<DataValue<?>> entry : newMap.int2ObjectEntrySet()) {
            int id = entry.getIntKey();
            if (isProfileOwnedId(id, ownedMask)) continue;
            DataValue<?> nextVal = entry.getValue();
            DataValue<?> prevVal = oldMap.get(id);
            if (prevVal == null || !Objects.equals(prevVal.value(), nextVal.value())) out.add(nextVal);
        }
    }

    private static void appendRestoredPatchEntries(
            Int2ObjectLinkedOpenHashMap<DataValue<?>> oldMap,
            Int2ObjectLinkedOpenHashMap<DataValue<?>> newMap,
            SceneSpec.MobNode next, SceneSpec.MobNode prev,
            int ownedMask, List<DataValue<?>> out
    ) {
        for (Int2ObjectMap.Entry<DataValue<?>> entry : oldMap.int2ObjectEntrySet()) {
            int id = entry.getIntKey();
            if (newMap.containsKey(id) || isProfileOwnedId(id, ownedMask)) continue;
            DataValue<?> restored = resolveDefaultValue(id, next, prev);
            if (restored != null) out.add(restored);
        }
    }

    private static void diffMobProfile(
            MobProfile prev, MobProfile next, byte prevPatchFlags, byte nextPatchFlags, List<DataValue<?>> out
    ) {
        byte prevFlags = (byte) (prevPatchFlags | prev.entityFlags());
        byte nextFlags = (byte) (nextPatchFlags | next.entityFlags());
        if (prevFlags != nextFlags) out.add(new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, nextFlags));
        if (!Objects.equals(prev.customName(), next.customName())) {
            out.add(new DataValue<>(ID_CUSTOM_NAME, EntityDataSerializers.OPTIONAL_COMPONENT,
                    next.customName() != null ? Optional.of(PaperAdventure.asVanilla(next.customName())) : Optional.empty()));
        }
        if (prev.customNameVisible() != next.customNameVisible()) {
            out.add(new DataValue<>(ID_CUSTOM_NAME_VISIBLE, EntityDataSerializers.BOOLEAN, next.customNameVisible()));
        }
        if (!Objects.equals(prev.pose(), next.pose())) {
            var nmsPose = next.pose() != null ? toNmsPose(next.pose()) : net.minecraft.world.entity.Pose.STANDING;
            out.add(new DataValue<>(ID_POSE, EntityDataSerializers.POSE, nmsPose));
        }
        if (prev.livingFlags() != next.livingFlags()) {
            out.add(new DataValue<>(ID_LIVING_FLAGS, EntityDataSerializers.BYTE, next.livingFlags()));
        }
    }

    private static void diffArmorStandRig(@Nullable ArmorStandRig prev, @Nullable ArmorStandRig next, List<DataValue<?>> out) {
        if (Objects.equals(prev, next) || next == null) return;
        if (prev == null || prev.flags() != next.flags()) out.add(new DataValue<>(ID_ARMOR_STAND_FLAGS, EntityDataSerializers.BYTE, next.flags()));
        diffLimb(ID_ARMOR_STAND_HEAD, prev != null ? prev.head() : null, next.head(), out);
        diffLimb(ID_ARMOR_STAND_BODY, prev != null ? prev.body() : null, next.body(), out);
        diffLimb(ID_ARMOR_STAND_LEFT_ARM, prev != null ? prev.leftArm() : null, next.leftArm(), out);
        diffLimb(ID_ARMOR_STAND_RIGHT_ARM, prev != null ? prev.rightArm() : null, next.rightArm(), out);
        diffLimb(ID_ARMOR_STAND_LEFT_LEG, prev != null ? prev.leftLeg() : null, next.leftLeg(), out);
        diffLimb(ID_ARMOR_STAND_RIGHT_LEG, prev != null ? prev.rightLeg() : null, next.rightLeg(), out);
    }

    private static void diffLimb(int id, @Nullable Vector3fc prev, Vector3fc next, List<DataValue<?>> out) {
        if (!Objects.equals(prev, next)) out.add(new DataValue<>(id, EntityDataSerializers.ROTATIONS, toNmsRotations(next)));
    }

    private static void diffMannequinSpecific(
            SceneSpec.MannequinNode prev, SceneSpec.MannequinNode next,
            MannequinStyle ps, MannequinStyle ns, List<DataValue<?>> out
    ) {
        if (ps.leftHanded() != ns.leftHanded()) out.add(new DataValue<>(ID_AVATAR_MAIN_HAND, EntityDataSerializers.HUMANOID_ARM, toNmsArm(ns.leftHanded())));
        if (ps.skinLayers() != ns.skinLayers()) out.add(new DataValue<>(ID_AVATAR_SKIN_LAYERS, EntityDataSerializers.BYTE, ns.skinLayers()));
        if (!Objects.equals(prev.skin(), next.skin())) out.add(new DataValue<>(ID_MANNEQUIN_PROFILE, EntityDataSerializers.RESOLVABLE_PROFILE, toNmsProfile(next.skin())));
        if (ps.immovable() != ns.immovable()) out.add(new DataValue<>(ID_MANNEQUIN_IMMOVABLE, EntityDataSerializers.BOOLEAN, ns.immovable()));
        var prevDesc = (!ps.hideDescription() && ps.description() != null) ? ps.description() : null;
        var nextDesc = (!ns.hideDescription() && ns.description() != null) ? ns.description() : null;
        if (!Objects.equals(prevDesc, nextDesc)) {
            out.add(new DataValue<>(ID_MANNEQUIN_DESCRIPTION, EntityDataSerializers.OPTIONAL_COMPONENT,
                    nextDesc != null ? Optional.of(PaperAdventure.asVanilla(nextDesc)) : Optional.empty()));
        }
    }

    private static Int2ObjectLinkedOpenHashMap<DataValue<?>> buildPatchOnlyMap(SceneSpec.MobNode mob) {
        Int2ObjectLinkedOpenHashMap<DataValue<?>> map = new Int2ObjectLinkedOpenHashMap<>(8);
        putPatch(map, mob.baseState());
        putPatch(map, mob.stateOverlay());
        return map;
    }

    private static void putPatch(Int2ObjectLinkedOpenHashMap<DataValue<?>> map, @Nullable EntityStatePatch patch) {
        if (patch == null) return;
        Object[] raw = patch.rawValues();
        for (int i = 0; i < raw.length; i++) {
            DataValue<?> entry = (DataValue<?>) raw[i];
            map.put(entry.id(), entry);
        }
    }

    private static void applyMobProfile(Int2ObjectLinkedOpenHashMap<DataValue<?>> map, MobProfile p) {
        byte flags = (byte) (readByteFlag(map.get(ID_ENTITY_FLAGS)) | p.entityFlags());
        map.put(ID_ENTITY_FLAGS, new DataValue<>(ID_ENTITY_FLAGS, EntityDataSerializers.BYTE, flags));
        map.put(ID_CUSTOM_NAME, new DataValue<>(ID_CUSTOM_NAME, EntityDataSerializers.OPTIONAL_COMPONENT,
                p.customName() != null ? Optional.of(PaperAdventure.asVanilla(p.customName())) : Optional.empty()));
        map.put(ID_CUSTOM_NAME_VISIBLE, new DataValue<>(ID_CUSTOM_NAME_VISIBLE, EntityDataSerializers.BOOLEAN, p.customNameVisible()));
        map.put(ID_SILENT, new DataValue<>(ID_SILENT, EntityDataSerializers.BOOLEAN, true));
        map.put(ID_NO_GRAVITY, new DataValue<>(ID_NO_GRAVITY, EntityDataSerializers.BOOLEAN, true));
        if (p.pose() != null) map.put(ID_POSE, new DataValue<>(ID_POSE, EntityDataSerializers.POSE, toNmsPose(p.pose())));
        if (p.livingFlags() != 0) map.put(ID_LIVING_FLAGS, new DataValue<>(ID_LIVING_FLAGS, EntityDataSerializers.BYTE, p.livingFlags()));
    }

    private static void applyArmorStandRig(Int2ObjectLinkedOpenHashMap<DataValue<?>> map, ArmorStandRig rig) {
        map.put(ID_ARMOR_STAND_FLAGS, new DataValue<>(ID_ARMOR_STAND_FLAGS, EntityDataSerializers.BYTE, rig.flags()));
        map.put(ID_ARMOR_STAND_HEAD, new DataValue<>(ID_ARMOR_STAND_HEAD, EntityDataSerializers.ROTATIONS, toNmsRotations(rig.head())));
        map.put(ID_ARMOR_STAND_BODY, new DataValue<>(ID_ARMOR_STAND_BODY, EntityDataSerializers.ROTATIONS, toNmsRotations(rig.body())));
        map.put(ID_ARMOR_STAND_LEFT_ARM, new DataValue<>(ID_ARMOR_STAND_LEFT_ARM, EntityDataSerializers.ROTATIONS, toNmsRotations(rig.leftArm())));
        map.put(ID_ARMOR_STAND_RIGHT_ARM, new DataValue<>(ID_ARMOR_STAND_RIGHT_ARM, EntityDataSerializers.ROTATIONS, toNmsRotations(rig.rightArm())));
        map.put(ID_ARMOR_STAND_LEFT_LEG, new DataValue<>(ID_ARMOR_STAND_LEFT_LEG, EntityDataSerializers.ROTATIONS, toNmsRotations(rig.leftLeg())));
        map.put(ID_ARMOR_STAND_RIGHT_LEG, new DataValue<>(ID_ARMOR_STAND_RIGHT_LEG, EntityDataSerializers.ROTATIONS, toNmsRotations(rig.rightLeg())));
    }

    private static int profileOwnedMask(MobProfile prev, MobProfile next) {
        return (next.pose() != null ? 1 : 0)
                | (next.armorStandRig() != null ? 2 : 0)
                | ((prev.livingFlags() != 0 || next.livingFlags() != 0) ? 4 : 0);
    }

    private static boolean isProfileOwnedId(int id, int ownedMask) {
        if (id == ID_ENTITY_FLAGS || id == ID_CUSTOM_NAME || id == ID_CUSTOM_NAME_VISIBLE
                || id == ID_SILENT || id == ID_NO_GRAVITY) return true;
        if ((ownedMask & 1) != 0 && id == ID_POSE) return true;
        if ((ownedMask & 4) != 0 && id == ID_LIVING_FLAGS) return true;
        return (ownedMask & 2) != 0 && id >= ID_ARMOR_STAND_FLAGS && id <= ID_ARMOR_STAND_RIGHT_LEG;
    }

    private static byte resolvePatchFlags(SceneSpec.MobNode mob) {
        DataValue<?> overlayVal = mob.stateOverlay() != null ? findById(mob.stateOverlay().rawValues(), ID_ENTITY_FLAGS) : null;
        if (overlayVal != null) return readByteFlag(overlayVal);
        DataValue<?> baseVal = mob.baseState() != null ? findById(mob.baseState().rawValues(), ID_ENTITY_FLAGS) : null;
        return readByteFlag(baseVal);
    }

    private static @Nullable DataValue<?> resolveDefaultValue(int id, SceneSpec.MobNode next, SceneSpec.MobNode prev) {
        DataValue<?> def = next.baseState() != null ? findById(next.baseState().rawDefaults(), id) : null;
        if (def != null) return def;
        def = prev.stateOverlay() != null ? findById(prev.stateOverlay().rawDefaults(), id) : null;
        if (def != null) return def;
        return prev.baseState() != null ? findById(prev.baseState().rawDefaults(), id) : null;
    }

    private static @Nullable DataValue<?> findById(Object[] sorted, int targetId) {
        int lo = 0;
        int hi = sorted.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            DataValue<?> entry = (DataValue<?>) sorted[mid];
            int id = entry.id();
            if (id == targetId) return entry;
            if (id < targetId) lo = mid + 1;
            else hi = mid - 1;
        }
        return null;
    }

    private static byte readByteFlag(@Nullable DataValue<?> existing) {
        return (existing != null && existing.value() instanceof Byte b) ? b : (byte) 0;
    }
}

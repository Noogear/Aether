package com.aether.engine.scene;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable appearance value objects shared by {@link SceneSpec.MobNode} and {@link SceneSpec.MannequinNode}.
 * Entity shared flags and LivingEntity item-use flags map 1:1 to MC 26.3 wire bitmasks for zero-branch encoding.
 */
public final class ActorAppearance {

    // MC 26.3 Entity DATA_SHARED_FLAGS_ID wire bitmask (zero-conversion encoding)
    public static final byte ENTITY_FLAG_ON_FIRE = 0x01;
    public static final byte ENTITY_FLAG_CROUCHING = 0x02;
    public static final byte ENTITY_FLAG_SPRINTING = 0x08;
    public static final byte ENTITY_FLAG_SWIMMING = 0x10;
    public static final byte ENTITY_FLAG_INVISIBLE = 0x20;
    public static final byte ENTITY_FLAG_GLOWING = 0x40;
    public static final byte ENTITY_FLAG_FALL_FLYING = (byte) 0x80;

    // MC 26.3 LivingEntity DATA_LIVING_ENTITY_FLAGS wire bitmask (zero-conversion encoding)
    public static final byte LIVING_FLAG_USING_ITEM = 0x01;
    public static final byte LIVING_FLAG_OFF_HAND = 0x02;
    public static final byte LIVING_FLAG_USING_MAIN_HAND = LIVING_FLAG_USING_ITEM;
    public static final byte LIVING_FLAG_USING_OFF_HAND = (byte) (LIVING_FLAG_USING_ITEM | LIVING_FLAG_OFF_HAND);
    public static final byte LIVING_FLAG_SPIN_ATTACK = 0x04;
    private static final byte LIVING_USE_MASK = (byte) (LIVING_FLAG_USING_ITEM | LIVING_FLAG_OFF_HAND);
    private static final byte VISUAL_ENTITY_MASK = (byte) (ENTITY_FLAG_ON_FIRE | ENTITY_FLAG_INVISIBLE | ENTITY_FLAG_GLOWING);

    private ActorAppearance() {}

    /** Zero-overhead ArmorStand 6-joint Euler rig (degrees) + client flags bitmask. */
    public record ArmorStandRig(
            Vector3fc head,
            Vector3fc body,
            Vector3fc leftArm,
            Vector3fc rightArm,
            Vector3fc leftLeg,
            Vector3fc rightLeg,
            byte flags
    ) {
        public static final byte FLAG_SMALL = 0x01;
        public static final byte FLAG_ARMS = 0x04;
        public static final byte FLAG_NO_BASEPLATE = 0x08;
        public static final byte FLAG_MARKER = 0x10;

        private static final Vector3fc DEFAULT_LEFT_ARM = new Vector3f(-10.0F, 0.0F, -10.0F);
        private static final Vector3fc DEFAULT_RIGHT_ARM = new Vector3f(-15.0F, 0.0F, 10.0F);
        private static final Vector3fc DEFAULT_LEFT_LEG = new Vector3f(-1.0F, 0.0F, -1.0F);
        private static final Vector3fc DEFAULT_RIGHT_LEG = new Vector3f(1.0F, 0.0F, 1.0F);

        public static final ArmorStandRig DEFAULT = new ArmorStandRig(
                SceneSpec.ZERO_VEC, SceneSpec.ZERO_VEC,
                DEFAULT_LEFT_ARM, DEFAULT_RIGHT_ARM, DEFAULT_LEFT_LEG, DEFAULT_RIGHT_LEG,
                (byte) (FLAG_ARMS | FLAG_NO_BASEPLATE)
        );

        public ArmorStandRig {
            Objects.requireNonNull(head, "head");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(leftArm, "leftArm");
            Objects.requireNonNull(rightArm, "rightArm");
            Objects.requireNonNull(leftLeg, "leftLeg");
            Objects.requireNonNull(rightLeg, "rightLeg");
        }

        public ArmorStandRig withHead(Vector3fc next) { return new ArmorStandRig(next, body, leftArm, rightArm, leftLeg, rightLeg, flags); }
        public ArmorStandRig withBody(Vector3fc next) { return new ArmorStandRig(head, next, leftArm, rightArm, leftLeg, rightLeg, flags); }
        public ArmorStandRig withLeftArm(Vector3fc next) { return new ArmorStandRig(head, body, next, rightArm, leftLeg, rightLeg, flags); }
        public ArmorStandRig withRightArm(Vector3fc next) { return new ArmorStandRig(head, body, leftArm, next, leftLeg, rightLeg, flags); }
        public ArmorStandRig withLeftLeg(Vector3fc next) { return new ArmorStandRig(head, body, leftArm, rightArm, next, rightLeg, flags); }
        public ArmorStandRig withRightLeg(Vector3fc next) { return new ArmorStandRig(head, body, leftArm, rightArm, leftLeg, next, flags); }
        public ArmorStandRig withFlags(byte nextFlags) { return new ArmorStandRig(head, body, leftArm, rightArm, leftLeg, rightLeg, nextFlags); }
    }

    /** Shared visual &amp; animation profile for {@link SceneSpec.MobNode}. */
    public record MobProfile(
            @Nullable Component customName,
            boolean customNameVisible,
            byte entityFlags,
            byte livingFlags,
            @Nullable Pose pose,
            double scale,
            @Nullable ArmorStandRig armorStandRig
    ) {
        public static final MobProfile DEFAULT = new MobProfile(null, false, (byte) 0, (byte) 0, null, 1.0D, null);

        public MobProfile {
            if (!Double.isFinite(scale) || scale <= 0.0D) {
                throw new IllegalArgumentException("Mob scale must be positive and finite: " + scale);
            }
        }

        public boolean onFire() { return (entityFlags & ENTITY_FLAG_ON_FIRE) != 0; }
        public boolean crouching() { return (entityFlags & ENTITY_FLAG_CROUCHING) != 0; }
        public boolean sprinting() { return (entityFlags & ENTITY_FLAG_SPRINTING) != 0; }
        public boolean swimming() { return (entityFlags & ENTITY_FLAG_SWIMMING) != 0; }
        public boolean invisible() { return (entityFlags & ENTITY_FLAG_INVISIBLE) != 0; }
        public boolean glowing() { return (entityFlags & ENTITY_FLAG_GLOWING) != 0; }
        public boolean fallFlying() { return (entityFlags & ENTITY_FLAG_FALL_FLYING) != 0; }
        public boolean usingItem() { return (livingFlags & LIVING_FLAG_USING_ITEM) != 0; }
        public boolean usingOffHand() { return (livingFlags & LIVING_USE_MASK) == LIVING_FLAG_USING_OFF_HAND; }
        public boolean spinAttack() { return (livingFlags & LIVING_FLAG_SPIN_ATTACK) != 0; }

        public MobProfile withCustomName(@Nullable Component name, boolean visible) { return new MobProfile(name, visible, entityFlags, livingFlags, pose, scale, armorStandRig); }
        public MobProfile withPose(@Nullable Pose nextPose) { return new MobProfile(customName, customNameVisible, entityFlags, livingFlags, nextPose, scale, armorStandRig); }
        public MobProfile withScale(double nextScale) { return new MobProfile(customName, customNameVisible, entityFlags, livingFlags, pose, nextScale, armorStandRig); }
        public MobProfile withArmorStandRig(@Nullable ArmorStandRig rig) { return new MobProfile(customName, customNameVisible, entityFlags, livingFlags, pose, scale, rig); }
        public MobProfile withEntityFlags(byte nextEntityFlags) { return new MobProfile(customName, customNameVisible, nextEntityFlags, livingFlags, pose, scale, armorStandRig); }
        public MobProfile withEntityFlag(byte flagBit, boolean enabled) { return withEntityFlags(toggleBit(entityFlags, flagBit, enabled)); }
        public MobProfile withLivingFlags(byte nextLivingFlags) { return new MobProfile(customName, customNameVisible, entityFlags, nextLivingFlags, pose, scale, armorStandRig); }
        public MobProfile withUsingHand(@Nullable EquipmentSlot hand) { return withLivingFlags(applyUsingHand(livingFlags, hand)); }

        public MobProfile withFlags(boolean nextInvisible, boolean nextGlowing, boolean nextOnFire) {
            return withEntityFlags(applyVisualBits(entityFlags, nextInvisible, nextGlowing, nextOnFire));
        }

        public MobProfile withSpinAttack(boolean enabled) {
            return new MobProfile(customName, customNameVisible, entityFlags,
                    toggleBit(livingFlags, LIVING_FLAG_SPIN_ATTACK, enabled),
                    syncPose(pose, Pose.SPIN_ATTACK, enabled), scale, armorStandRig);
        }
    }

    /** Visual &amp; posture configuration for MC 26.3 native {@link SceneSpec.MannequinNode}. */
    public record MannequinStyle(
            @Nullable Component customName,
            @Nullable Component description,
            @Nullable Pose pose,
            double scale,
            byte skinLayers,
            byte entityFlags,
            byte livingFlags,
            byte options
    ) {
        public static final byte ALL_SKIN_LAYERS = 0x7F;
        public static final byte FLAG_CUSTOM_NAME_VISIBLE = 0x01;
        public static final byte FLAG_HIDE_DESCRIPTION = 0x02;
        public static final byte FLAG_IMMOVABLE = 0x04;
        public static final byte FLAG_LEFT_HANDED = 0x08;

        public static final MannequinStyle DEFAULT = new MannequinStyle(
                null, null, Pose.STANDING, 1.0D, ALL_SKIN_LAYERS, (byte) 0, (byte) 0,
                (byte) (FLAG_HIDE_DESCRIPTION | FLAG_IMMOVABLE)
        );

        public MannequinStyle {
            if (!Double.isFinite(scale) || scale <= 0.0D) {
                throw new IllegalArgumentException("Mannequin scale must be positive and finite: " + scale);
            }
        }

        public boolean customNameVisible() { return (options & FLAG_CUSTOM_NAME_VISIBLE) != 0; }
        public boolean hideDescription() { return (options & FLAG_HIDE_DESCRIPTION) != 0; }
        public boolean immovable() { return (options & FLAG_IMMOVABLE) != 0; }
        public boolean leftHanded() { return (options & FLAG_LEFT_HANDED) != 0; }
        public boolean onFire() { return (entityFlags & ENTITY_FLAG_ON_FIRE) != 0; }
        public boolean crouching() { return (entityFlags & ENTITY_FLAG_CROUCHING) != 0; }
        public boolean sprinting() { return (entityFlags & ENTITY_FLAG_SPRINTING) != 0; }
        public boolean swimming() { return (entityFlags & ENTITY_FLAG_SWIMMING) != 0; }
        public boolean invisible() { return (entityFlags & ENTITY_FLAG_INVISIBLE) != 0; }
        public boolean glowing() { return (entityFlags & ENTITY_FLAG_GLOWING) != 0; }
        public boolean fallFlying() { return (entityFlags & ENTITY_FLAG_FALL_FLYING) != 0; }
        public boolean usingItem() { return (livingFlags & LIVING_FLAG_USING_ITEM) != 0; }
        public boolean usingOffHand() { return (livingFlags & LIVING_USE_MASK) == LIVING_FLAG_USING_OFF_HAND; }
        public boolean spinAttack() { return (livingFlags & LIVING_FLAG_SPIN_ATTACK) != 0; }

        public MannequinStyle withCustomName(@Nullable Component name, boolean visible) { return new MannequinStyle(name, description, pose, scale, skinLayers, entityFlags, livingFlags, toggleBit(options, FLAG_CUSTOM_NAME_VISIBLE, visible)); }
        public MannequinStyle withDescription(@Nullable Component nextDesc) { return new MannequinStyle(customName, nextDesc, pose, scale, skinLayers, entityFlags, livingFlags, toggleBit(options, FLAG_HIDE_DESCRIPTION, nextDesc == null)); }
        public MannequinStyle withPose(@Nullable Pose nextPose) { return new MannequinStyle(customName, description, nextPose, scale, skinLayers, entityFlags, livingFlags, options); }
        public MannequinStyle withScale(double nextScale) { return new MannequinStyle(customName, description, pose, nextScale, skinLayers, entityFlags, livingFlags, options); }
        public MannequinStyle withSkinLayers(byte layers) { return new MannequinStyle(customName, description, pose, scale, layers, entityFlags, livingFlags, options); }
        public MannequinStyle withLeftHanded(boolean left) { return new MannequinStyle(customName, description, pose, scale, skinLayers, entityFlags, livingFlags, toggleBit(options, FLAG_LEFT_HANDED, left)); }
        public MannequinStyle withImmovable(boolean nextImmovable) { return new MannequinStyle(customName, description, pose, scale, skinLayers, entityFlags, livingFlags, toggleBit(options, FLAG_IMMOVABLE, nextImmovable)); }
        public MannequinStyle withEntityFlags(byte nextEntityFlags) { return new MannequinStyle(customName, description, pose, scale, skinLayers, nextEntityFlags, livingFlags, options); }
        public MannequinStyle withEntityFlag(byte flagBit, boolean enabled) { return withEntityFlags(toggleBit(entityFlags, flagBit, enabled)); }
        public MannequinStyle withVisualFlags(boolean nextInvisible, boolean nextGlowing, boolean nextOnFire) { return withEntityFlags(applyVisualBits(entityFlags, nextInvisible, nextGlowing, nextOnFire)); }
        public MannequinStyle withLivingFlags(byte nextLivingFlags) { return new MannequinStyle(customName, description, pose, scale, skinLayers, entityFlags, nextLivingFlags, options); }
        public MannequinStyle withSprinting(boolean enabled) { return withEntityFlag(ENTITY_FLAG_SPRINTING, enabled); }
        public MannequinStyle withUsingHand(@Nullable EquipmentSlot hand) { return withLivingFlags(applyUsingHand(livingFlags, hand)); }

        public MannequinStyle withCrouching(boolean enabled) {
            return new MannequinStyle(customName, description, syncPose(pose, Pose.SNEAKING, enabled), scale, skinLayers,
                    toggleBit(entityFlags, ENTITY_FLAG_CROUCHING, enabled), livingFlags, options);
        }

        public MannequinStyle withSwimming(boolean enabled) {
            return new MannequinStyle(customName, description, syncPose(pose, Pose.SWIMMING, enabled), scale, skinLayers,
                    toggleBit(entityFlags, ENTITY_FLAG_SWIMMING, enabled), livingFlags, options);
        }

        public MannequinStyle withFallFlying(boolean enabled) {
            return new MannequinStyle(customName, description, syncPose(pose, Pose.FALL_FLYING, enabled), scale, skinLayers,
                    toggleBit(entityFlags, ENTITY_FLAG_FALL_FLYING, enabled), livingFlags, options);
        }

        public MannequinStyle withSpinAttack(boolean enabled) {
            return new MannequinStyle(customName, description, syncPose(pose, Pose.SPIN_ATTACK, enabled), scale, skinLayers,
                    entityFlags, toggleBit(livingFlags, LIVING_FLAG_SPIN_ATTACK, enabled), options);
        }
    }

    private static byte toggleBit(byte current, byte mask, boolean enabled) {
        return enabled ? (byte) (current | mask) : (byte) (current & ~mask);
    }

    private static byte applyVisualBits(byte current, boolean invisible, boolean glowing, boolean onFire) {
        byte cleared = (byte) (current & ~VISUAL_ENTITY_MASK);
        return (byte) (cleared | (onFire ? ENTITY_FLAG_ON_FIRE : 0) | (invisible ? ENTITY_FLAG_INVISIBLE : 0)
                | (glowing ? ENTITY_FLAG_GLOWING : 0));
    }

    private static byte applyUsingHand(byte current, @Nullable EquipmentSlot hand) {
        byte base = (byte) (current & ~LIVING_USE_MASK);
        if (hand == null) return base;
        if (hand == EquipmentSlot.HAND) return (byte) (base | LIVING_FLAG_USING_MAIN_HAND);
        if (hand == EquipmentSlot.OFF_HAND) return (byte) (base | LIVING_FLAG_USING_OFF_HAND);
        throw new IllegalArgumentException("Using hand must be HAND, OFF_HAND, or null: " + hand);
    }

    private static @Nullable Pose syncPose(@Nullable Pose current, Pose target, boolean enabled) {
        if (enabled) return target;
        return current == target ? Pose.STANDING : current;
    }
}

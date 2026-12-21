package com.aether.engine.scene;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Pose;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable appearance value objects shared by {@link SceneSpec.MobNode} and {@link SceneSpec.MannequinNode}
 * (keeps every public record within &le; 8 parameters while covering ArmorStand 6-limb rigs,
 * entity poses, {@code Attributes.SCALE}, and Mannequin visual flags).
 */
public final class ActorAppearance {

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
            boolean invisible,
            boolean glowing,
            boolean onFire,
            @Nullable Pose pose,
            double scale,
            @Nullable ArmorStandRig armorStandRig
    ) {
        public static final MobProfile DEFAULT = new MobProfile(null, false, false, false, false, null, 1.0D, null);

        public MobProfile {
            if (!Double.isFinite(scale) || scale <= 0.0D) {
                throw new IllegalArgumentException("Mob scale must be positive and finite: " + scale);
            }
        }

        public MobProfile withCustomName(@Nullable Component name, boolean visible) {
            return new MobProfile(name, visible, invisible, glowing, onFire, pose, scale, armorStandRig);
        }

        public MobProfile withPose(@Nullable Pose nextPose) {
            return new MobProfile(customName, customNameVisible, invisible, glowing, onFire, nextPose, scale, armorStandRig);
        }

        public MobProfile withScale(double nextScale) {
            return new MobProfile(customName, customNameVisible, invisible, glowing, onFire, pose, nextScale, armorStandRig);
        }

        public MobProfile withArmorStandRig(@Nullable ArmorStandRig rig) {
            return new MobProfile(customName, customNameVisible, invisible, glowing, onFire, pose, scale, rig);
        }

        public MobProfile withFlags(boolean nextInvisible, boolean nextGlowing, boolean nextOnFire) {
            return new MobProfile(customName, customNameVisible, nextInvisible, nextGlowing, nextOnFire, pose, scale, armorStandRig);
        }
    }

    /** Visual &amp; posture configuration for MC 26.3 native {@link SceneSpec.MannequinNode}. */
    public record MannequinStyle(
            @Nullable Component customName,
            @Nullable Component description,
            @Nullable Pose pose,
            double scale,
            byte skinLayers,
            boolean leftHanded,
            byte flags
    ) {
        public static final byte ALL_SKIN_LAYERS = 0x7F;
        public static final byte FLAG_CUSTOM_NAME_VISIBLE = 0x01;
        public static final byte FLAG_HIDE_DESCRIPTION = 0x02;
        public static final byte FLAG_IMMOVABLE = 0x04;
        public static final byte FLAG_INVISIBLE = 0x08;
        public static final byte FLAG_GLOWING = 0x10;
        public static final byte FLAG_ON_FIRE = 0x20;

        public static final MannequinStyle DEFAULT = new MannequinStyle(
                null, null, Pose.STANDING, 1.0D, ALL_SKIN_LAYERS, false,
                (byte) (FLAG_HIDE_DESCRIPTION | FLAG_IMMOVABLE)
        );

        public MannequinStyle {
            if (!Double.isFinite(scale) || scale <= 0.0D) {
                throw new IllegalArgumentException("Mannequin scale must be positive and finite: " + scale);
            }
        }

        public boolean customNameVisible() { return (flags & FLAG_CUSTOM_NAME_VISIBLE) != 0; }
        public boolean hideDescription() { return (flags & FLAG_HIDE_DESCRIPTION) != 0; }
        public boolean immovable() { return (flags & FLAG_IMMOVABLE) != 0; }
        public boolean invisible() { return (flags & FLAG_INVISIBLE) != 0; }
        public boolean glowing() { return (flags & FLAG_GLOWING) != 0; }
        public boolean onFire() { return (flags & FLAG_ON_FIRE) != 0; }

        public MannequinStyle withCustomName(@Nullable Component name, boolean visible) {
            byte nextFlags = visible ? (byte) (flags | FLAG_CUSTOM_NAME_VISIBLE) : (byte) (flags & ~FLAG_CUSTOM_NAME_VISIBLE);
            return new MannequinStyle(name, description, pose, scale, skinLayers, leftHanded, nextFlags);
        }

        public MannequinStyle withDescription(@Nullable Component nextDesc) {
            byte nextFlags = nextDesc == null ? (byte) (flags | FLAG_HIDE_DESCRIPTION) : (byte) (flags & ~FLAG_HIDE_DESCRIPTION);
            return new MannequinStyle(customName, nextDesc, pose, scale, skinLayers, leftHanded, nextFlags);
        }

        public MannequinStyle withPose(@Nullable Pose nextPose) {
            return new MannequinStyle(customName, description, nextPose, scale, skinLayers, leftHanded, flags);
        }

        public MannequinStyle withScale(double nextScale) {
            return new MannequinStyle(customName, description, pose, nextScale, skinLayers, leftHanded, flags);
        }

        public MannequinStyle withSkinLayers(byte layers) {
            return new MannequinStyle(customName, description, pose, scale, layers, leftHanded, flags);
        }

        public MannequinStyle withLeftHanded(boolean left) {
            return new MannequinStyle(customName, description, pose, scale, skinLayers, left, flags);
        }
    }
}

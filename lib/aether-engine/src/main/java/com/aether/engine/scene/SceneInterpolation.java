package com.aether.engine.scene;

import com.aether.core.math.FastTrig;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;

import java.util.Objects;

/**
 * Client/server animation interpolation primitives shared by virtual pets, NPCs, armor-stand rigs,
 * and Display animations: easing curves, keyframe 3D vector/Euler sampling, shortest-arc angle math,
 * quaternion SLERP, and a stateful {@link PoseSmoother} eliminating snap transitions between actions.
 */
public final class SceneInterpolation {

    private SceneInterpolation() {}

    /** Easing curves clamping {@code t} into {@code [0, 1]}. */
    public enum Easing {
        LINEAR {
            @Override public float apply(float t) { return clamp01(t); }
        },
        SMOOTHSTEP {
            @Override public float apply(float t) {
                float c = clamp01(t);
                return c * c * (3.0F - 2.0F * c);
            }
        },
        EASE_IN_OUT_CUBIC {
            @Override public float apply(float t) {
                float c = clamp01(t);
                if (c < 0.5F) return 4.0F * c * c * c;
                float inv = -2.0F * c + 2.0F;
                return 1.0F - (inv * inv * inv) * 0.5F;
            }
        },
        EASE_OUT_BACK {
            @Override public float apply(float t) {
                float c = clamp01(t) - 1.0F;
                return 1.0F + 2.70158F * c * c * c + 1.70158F * c * c;
            }
        };

        public abstract float apply(float t);
    }

    /** Immutable 3-axis keyframe at {@code tick} (Euler degrees for {@code ArmorStandRig} or translation/scale). */
    public record Keyframe3f(int tick, float x, float y, float z) {}

    public static float clamp01(float t) {
        return t <= 0.0F ? 0.0F : (t >= 1.0F ? 1.0F : t);
    }

    /** Normalizes {@code degrees} into {@code [-180, 180)}. */
    public static float normalizeAngle(float degrees) {
        return FastTrig.normalizeAngle(degrees);
    }

    /** Shortest signed angular delta in {@code [-180, 180]} from {@code fromDeg} to {@code toDeg}. */
    public static float angleDelta(float fromDeg, float toDeg) {
        return FastTrig.angleDelta(fromDeg, toDeg);
    }

    /** Shortest-arc angular interpolation avoiding +/-180-degree wrap-around flips. */
    public static float lerpAngle(float fromDeg, float toDeg, float t) {
        return normalizeAngle(fromDeg + angleDelta(fromDeg, toDeg) * clamp01(t));
    }

    /** Samples a sorted {@link Keyframe3f} track into a caller-reused {@link Vector3f} with zero heap allocation. */
    public static void sampleVec3(Keyframe3f[] frames, int tick, Easing easing, Vector3f out) {
        Objects.requireNonNull(frames, "frames");
        Objects.requireNonNull(easing, "easing");
        Objects.requireNonNull(out, "out");
        if (frames.length == 0) {
            throw new IllegalArgumentException("Keyframe track must not be empty");
        }
        Keyframe3f first = frames[0];
        if (tick <= first.tick()) {
            out.set(first.x(), first.y(), first.z());
            return;
        }
        int lastIdx = frames.length - 1;
        Keyframe3f last = frames[lastIdx];
        if (tick >= last.tick()) {
            out.set(last.x(), last.y(), last.z());
            return;
        }
        for (int i = 0; i < lastIdx; i++) {
            Keyframe3f a = frames[i], b = frames[i + 1];
            int span = b.tick() - a.tick();
            if (span <= 0) {
                throw new IllegalArgumentException("Keyframe ticks must be strictly increasing: " + a.tick() + " -> " + b.tick());
            }
            if (tick >= a.tick() && tick <= b.tick()) {
                float k = easing.apply((tick - a.tick()) / (float) span);
                out.set(a.x() + (b.x() - a.x()) * k, a.y() + (b.y() - a.y()) * k, a.z() + (b.z() - a.z()) * k);
                return;
            }
        }
    }

    /** Spherical-linear rotation interpolation writing into caller-reused {@code out} with zero allocation. */
    public static void sampleRotation(Quaternionfc from, Quaternionfc to, float t, Easing easing, Quaternionf out) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(easing, "easing");
        Objects.requireNonNull(out, "out");
        from.slerp(to, clamp01(easing.apply(t)), out);
    }

    /**
     * Primitive scalar smoother eliminating abrupt render-offset and rotation snaps when actions start,
     * switch phases, complete, or are preempted mid-flight (supports independent body and head yaw).
     */
    public static final class PoseSmoother {
        private static final double RECOVER_POS_DECAY = 0.62D;
        private static final float RECOVER_ROT_DECAY = 0.60F;
        private static final double BLEND_POS_ALPHA = 0.40D;
        private static final float BLEND_ROT_ALPHA = 0.40F;
        private static final double STEP_JUMP_THRESHOLD = 0.16D;
        private static final double CHASE_POS_ALPHA = 0.48D;
        private static final float YAW_JUMP_THRESHOLD = 40.0F;
        private static final float CHASE_YAW_ALPHA = 0.42F;
        private static final float PITCH_JUMP_THRESHOLD = 15.0F;
        private static final float CHASE_PITCH_ALPHA = 0.45F;
        private static final double POS_EPS = 0.002D;
        private static final float ROT_EPS = 0.4F;

        private double x, y, z;
        private float bodyYaw, pitch, headYaw;
        private int blendInTicks;

        public void beginBlend(int ticks) {
            if (ticks < 0) throw new IllegalArgumentException("blend ticks must be >= 0: " + ticks);
            this.blendInTicks = ticks;
        }

        /** Smoothly chases an active action's target offset and rotation (body yaw, pitch, head yaw). */
        public void stepActive(
                double targetX, double targetY, double targetZ,
                float targetBodyYaw, float targetPitch, float targetHeadYaw
        ) {
            float normBody = normalizeAngle(targetBodyYaw);
            float normHead = normalizeAngle(targetHeadYaw);
            double dx = targetX - x, dy = targetY - y, dz = targetZ - z;
            float dBody = angleDelta(bodyYaw, normBody);
            float dPitch = targetPitch - pitch;
            float dHead = angleDelta(headYaw, normHead);
            if (blendInTicks > 0) {
                blendInTicks--;
                x += dx * BLEND_POS_ALPHA;
                y += dy * BLEND_POS_ALPHA;
                z += dz * BLEND_POS_ALPHA;
                bodyYaw = normalizeAngle(bodyYaw + dBody * BLEND_ROT_ALPHA);
                pitch += dPitch * BLEND_ROT_ALPHA;
                headYaw = normalizeAngle(headYaw + dHead * BLEND_ROT_ALPHA);
                return;
            }
            x = Math.abs(dx) > STEP_JUMP_THRESHOLD ? x + dx * CHASE_POS_ALPHA : targetX;
            y = Math.abs(dy) > STEP_JUMP_THRESHOLD ? y + dy * CHASE_POS_ALPHA : targetY;
            z = Math.abs(dz) > STEP_JUMP_THRESHOLD ? z + dz * CHASE_POS_ALPHA : targetZ;
            bodyYaw = Math.abs(dBody) > YAW_JUMP_THRESHOLD ? normalizeAngle(bodyYaw + dBody * CHASE_YAW_ALPHA) : normBody;
            pitch = Math.abs(dPitch) > PITCH_JUMP_THRESHOLD ? pitch + dPitch * CHASE_PITCH_ALPHA : targetPitch;
            headYaw = Math.abs(dHead) > YAW_JUMP_THRESHOLD ? normalizeAngle(headYaw + dHead * CHASE_YAW_ALPHA) : normHead;
        }

        /** Exponentially decays residual action offsets back to zero when returning to idle locomotion. */
        public void stepRecover() {
            x = decayPos(x);
            y = decayPos(y);
            z = decayPos(z);
            bodyYaw = decayAngle(bodyYaw);
            pitch = Math.abs(pitch) < ROT_EPS ? 0.0F : pitch * RECOVER_ROT_DECAY;
            headYaw = decayAngle(headYaw);
        }

        public double x() { return x; }
        public double y() { return y; }
        public double z() { return z; }
        public float bodyYaw() { return bodyYaw; }
        public float pitch() { return pitch; }
        public float headYaw() { return headYaw; }

        public boolean isRecovering() {
            return x != 0.0D || y != 0.0D || z != 0.0D || bodyYaw != 0.0F || pitch != 0.0F || headYaw != 0.0F;
        }

        public void reset() {
            x = y = z = 0.0D;
            bodyYaw = pitch = headYaw = 0.0F;
            blendInTicks = 0;
        }

        private static double decayPos(double v) { return Math.abs(v) < POS_EPS ? 0.0D : v * RECOVER_POS_DECAY; }

        private static float decayAngle(float deg) {
            float norm = normalizeAngle(deg);
            return Math.abs(norm) < ROT_EPS ? 0.0F : normalizeAngle(norm * RECOVER_ROT_DECAY);
        }
    }
}

package com.aether.pets.app.navigation;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.math.FastTrig;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.config.PetsRuntimeConfig;
import org.joml.Vector3f;

/**
 * Emulates vanilla player torso rotation ({@code bodyYaw} deadzone while stationary, velocity
 * alignment while moving) and velocity lead compensation for mob/armor-stand shoulder perches.
 */
@HotPath
public final class ShoulderPerchTracker {

    private final float deadzoneDeg;
    private final boolean detachOnSprint;
    private final boolean detachOnGlide;
    private final double mobOffsetX;
    private final double mobOffsetY;

    private boolean initialized;
    private double lastOwnerX;
    private double lastOwnerZ;
    private double ownerScale = 1.0D;
    private float emulatedBodyYaw;
    private boolean detached;

    public ShoulderPerchTracker(PetsRuntimeConfig.PerchConfig perch) {
        this.deadzoneDeg = (float) perch.mobBodyYawDeadzoneDeg();
        this.detachOnSprint = perch.detachOnSprint();
        this.detachOnGlide = perch.detachOnGlide();
        this.mobOffsetX = perch.offsets().mobX();
        this.mobOffsetY = perch.offsets().mobY();
    }

    /** Returns {@code true} when sprint/glide temporarily detaches a mob pet into follow flight. */
    public boolean isDetached() { return detached; }
    public float emulatedBodyYaw() { return emulatedBodyYaw; }

    /** Updates the owner's rendered entity scale applied to local shoulder offsets. */
    public void setOwnerScale(double scale) {
        if (!Double.isFinite(scale) || scale <= 0.0D) {
            throw new IllegalArgumentException("ownerScale must be finite and > 0: " + scale);
        }
        this.ownerScale = scale;
    }

    /** Resets cached owner position and emulated torso yaw. */
    @ZeroAlloc
    public void reset(double ownerX, double ownerZ, float ownerYaw) {
        this.initialized = true;
        this.lastOwnerX = ownerX;
        this.lastOwnerZ = ownerZ;
        this.emulatedBodyYaw = SceneInterpolation.normalizeAngle(ownerYaw);
        this.detached = false;
    }

    /**
     * Updates torso yaw and writes the perched world-space target into {@code outXyz[0..2]}.
     * Returns {@code true} if the pet remains firmly perched, or {@code false} if temporarily detached.
     */
    @ZeroAlloc
    public boolean update(
            PetMode mode, double ownerX, double ownerY, double ownerZ, double ownerEyeHeight,
            float ownerHeadYaw, boolean sprinting, boolean gliding, double[] outXyz
    ) {
        if (!initialized) {
            reset(ownerX, ownerZ, ownerHeadYaw);
        }
        double moveX = ownerX - lastOwnerX;
        double moveZ = ownerZ - lastOwnerZ;
        lastOwnerX = ownerX;
        lastOwnerZ = ownerZ;
        double leadX = Math.clamp(moveX, -1.5D, 1.5D);
        double leadZ = Math.clamp(moveZ, -1.5D, 1.5D);
        detached = (detachOnSprint && sprinting) || (detachOnGlide && gliding);
        updateBodyYaw(moveX, moveZ, ownerHeadYaw);
        double side = mode == PetMode.PERCH_LEFT ? -1.0D : 1.0D;
        double bodyRad = Math.toRadians(emulatedBodyYaw);
        double sin = FastTrig.sin(bodyRad);
        double cos = FastTrig.cos(bodyRad);
        double scaledX = mobOffsetX * ownerScale;
        double scaledY = mobOffsetY * ownerScale;
        outXyz[0] = ownerX + FastTrig.localToWorldX(sin, cos, side * scaledX, 0.0D) + leadX;
        outXyz[1] = ownerY + ownerEyeHeight + scaledY;
        outXyz[2] = ownerZ + FastTrig.localToWorldZ(sin, cos, side * scaledX, 0.0D) + leadZ;
        return !detached;
    }

    /** Computes the local {@code DisplayTransform#translation} offset for display-entity shoulder mounts. */
    public static Vector3f displayShoulderTranslation(
            PetMode mode, PetsRuntimeConfig.ShoulderOffsets offsets, double ownerScale
    ) {
        float side = mode == PetMode.PERCH_LEFT ? -1.0F : 1.0F;
        return new Vector3f(
                (float) (side * offsets.displayX() * ownerScale),
                (float) (offsets.displayY() * ownerScale),
                0.0F
        );
    }

    private void updateBodyYaw(double moveX, double moveZ, float headYaw) {
        double moveSq = moveX * moveX + moveZ * moveZ;
        if (moveSq > 0.0009D) {
            float moveYaw = (float) -Math.toDegrees(Math.atan2(moveX, moveZ));
            float diff = SceneInterpolation.angleDelta(emulatedBodyYaw, moveYaw);
            emulatedBodyYaw = SceneInterpolation.normalizeAngle(emulatedBodyYaw + diff * 0.35F);
        }
        float headDelta = SceneInterpolation.angleDelta(emulatedBodyYaw, headYaw);
        if (headDelta > deadzoneDeg) {
            emulatedBodyYaw = SceneInterpolation.normalizeAngle(headYaw - deadzoneDeg);
        } else if (headDelta < -deadzoneDeg) {
            emulatedBodyYaw = SceneInterpolation.normalizeAngle(headYaw + deadzoneDeg);
        }
    }
}

package com.aether.engine.spatial;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.math.FastTrig;

/**
 * Primitive damped spring solver separating physical coordinates from optional sinusoidal render
 * bobbing, using semi-implicit damping for stability across high damping coefficients.
 */
@HotPath
public final class SpringMover {

    private static final double DT = 0.05D;

    private final double stiffness;
    private final double invDamp;
    private final double maxSpeed;
    private final double maxSpeedSq;
    private final double bobbingAmplitude;
    private final double bobbingFrequency;

    private double px;
    private double py;
    private double pz;
    private double vx;
    private double vy;
    private double vz;
    private float yaw;
    private float pitch;
    private double bobbingFactor = 1.0D;

    public SpringMover(
            double initialX, double initialY, double initialZ,
            double stiffness, double damping, double maxSpeed,
            double bobbingAmplitude, double bobbingFrequency
    ) {
        this.px = requireFinite(initialX, "initialX");
        this.py = requireFinite(initialY, "initialY");
        this.pz = requireFinite(initialZ, "initialZ");
        this.stiffness = requireNonNegative(stiffness, "stiffness");
        this.invDamp = 1.0D / (1.0D + requireNonNegative(damping, "damping") * DT);
        this.maxSpeed = requireNonNegative(maxSpeed, "maxSpeed");
        this.maxSpeedSq = maxSpeed * maxSpeed;
        this.bobbingAmplitude = requireFinite(bobbingAmplitude, "bobbingAmplitude");
        this.bobbingFrequency = requireFinite(bobbingFrequency, "bobbingFrequency");
    }

    public double x() { return px; }
    public double y() { return py; }
    public double z() { return pz; }
    public double velocityLengthSq() { return vx * vx + vy * vy + vz * vz; }
    public float yaw() { return yaw; }
    public float pitch() { return pitch; }
    public double bobbingFactor() { return bobbingFactor; }

    /** Resets position and clears velocity immediately without interpolation. */
    @ZeroAlloc
    public void snapTo(double x, double y, double z, float yaw, float pitch) {
        this.px = x;
        this.py = y;
        this.pz = z;
        this.vx = 0.0D;
        this.vy = 0.0D;
        this.vz = 0.0D;
        this.yaw = FastTrig.normalizeAngle(yaw);
        this.pitch = clampPitch(pitch);
    }

    /** Advances spring physics by one 50ms tick using primitive scalars. */
    @ZeroAlloc
    public void step(
            double targetX, double targetY, double targetZ,
            double steerX, double steerY, double steerZ,
            float desiredYaw, float desiredPitch
    ) {
        double dx = targetX - px;
        double dy = targetY - py;
        double dz = targetZ - pz;
        double distSq = dx * dx + dy * dy + dz * dz;
        double velSq = vx * vx + vy * vy + vz * vz;
        double steerSq = steerX * steerX + steerY * steerY + steerZ * steerZ;
        if (distSq < 1.0e-5D && velSq < 1.0e-5D && steerSq < 1.0e-5D) {
            vx = 0.0D;
            vy = 0.0D;
            vz = 0.0D;
        } else {
            integrate(dx, dy, dz, steerX, steerY, steerZ);
        }
        float yawDiff = FastTrig.angleDelta(this.yaw, desiredYaw);
        this.yaw = FastTrig.normalizeAngle(this.yaw + yawDiff * 0.35F);
        this.pitch = clampPitch(this.pitch + (clampPitch(desiredPitch) - this.pitch) * 0.35F);
    }

    /** Writes visual render coordinates combining physics position, breathing bobbing, and offsets. */
    @ZeroAlloc
    public void computeRenderPosition(
            long tick, int phaseSeed, double offX, double offY, double offZ,
            boolean suppressBobbing, double[] outXyz
    ) {
        bobbingFactor = suppressBobbing
                ? Math.max(0.0D, bobbingFactor - 0.2D)
                : Math.min(1.0D, bobbingFactor + 0.2D);
        double bobbingY = bobbingAmplitude * bobbingFactor * FastTrig.sin(bobbingFrequency * (tick + phaseSeed));
        outXyz[0] = px + offX;
        outXyz[1] = py + bobbingY + offY;
        outXyz[2] = pz + offZ;
    }

    /** Computes Minecraft yaw degrees pointing horizontally from source toward target. */
    @ZeroAlloc
    public static float computeYawTo(double fromX, double fromZ, double toX, double toZ) {
        return computeYawTo(fromX, fromZ, toX, toZ, 0.0F);
    }

    /** Computes Minecraft yaw degrees pointing toward target, preserving {@code fallbackYaw} when aligned. */
    @ZeroAlloc
    public static float computeYawTo(double fromX, double fromZ, double toX, double toZ, float fallbackYaw) {
        double dx = toX - fromX;
        double dz = toZ - fromZ;
        if (dx * dx + dz * dz < 1.0e-6D) {
            return fallbackYaw;
        }
        return (float) -Math.toDegrees(Math.atan2(dx, dz));
    }

    /** Computes clamped Minecraft pitch degrees pointing from source toward target. */
    @ZeroAlloc
    public static float computePitchTo(
            double fromX, double fromY, double fromZ, double toX, double toY, double toZ
    ) {
        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 1.0e-6D) {
            return dy >= 0.0D ? -60.0F : 60.0F;
        }
        return clampPitch((float) Math.toDegrees(Math.atan2(-dy, horiz)));
    }

    private static float clampPitch(float pitch) {
        return Math.max(-60.0F, Math.min(60.0F, pitch));
    }

    private void integrate(double dx, double dy, double dz, double steerX, double steerY, double steerZ) {
        double nvx = (vx + (dx * stiffness + steerX) * DT) * invDamp;
        double nvy = (vy + (dy * stiffness + steerY) * DT) * invDamp;
        double nvz = (vz + (dz * stiffness + steerZ) * DT) * invDamp;
        double newVelSq = nvx * nvx + nvy * nvy + nvz * nvz;
        if (newVelSq > maxSpeedSq && newVelSq > 1.0e-12D) {
            double scale = maxSpeed / Math.sqrt(newVelSq);
            nvx *= scale;
            nvy *= scale;
            nvz *= scale;
        }
        vx = nvx;
        vy = nvy;
        vz = nvz;
        px += nvx * DT;
        py += nvy * DT;
        pz += nvz * DT;
    }

    private static double requireFinite(double value, String name) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException(name + " must be finite: " + value);
        return value;
    }

    private static double requireNonNegative(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0D) {
            throw new IllegalArgumentException(name + " must be finite and >= 0: " + value);
        }
        return value;
    }
}

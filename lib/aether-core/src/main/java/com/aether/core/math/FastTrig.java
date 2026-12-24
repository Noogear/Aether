package com.aether.core.math;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;

/**
 * Precomputed 4096-entry sine and cosine lookup table for entity animations, orbital motion,
 * and particle trajectories where exact IEEE-754 transcendental precision is unnecessary.
 */
@ThreadSafe
public final class FastTrig {

    private static final int TABLE_BITS = 12;
    private static final int TABLE_SIZE = 1 << TABLE_BITS;
    private static final int TABLE_MASK = TABLE_SIZE - 1;
    private static final double TWO_PI = Math.PI * 2.0D;
    private static final double RAD_TO_INDEX = TABLE_SIZE / TWO_PI;
    private static final int QUARTER_TURN = TABLE_SIZE >> 2;
    private static final double[] SIN_TABLE = buildTable();

    private FastTrig() {}

    private static double[] buildTable() {
        double[] table = new double[TABLE_SIZE];
        for (int i = 0; i < TABLE_SIZE; i++) {
            table[i] = Math.sin((i * TWO_PI) / TABLE_SIZE);
        }
        return table;
    }

    /** Returns an approximate sine for {@code radians} from the 4096-entry table. */
    @ZeroAlloc
    public static double sin(double radians) {
        return SIN_TABLE[((int) Math.round(radians * RAD_TO_INDEX)) & TABLE_MASK];
    }

    /** Returns an approximate cosine for {@code radians} from the 4096-entry table. */
    @ZeroAlloc
    public static double cos(double radians) {
        return SIN_TABLE[(((int) Math.round(radians * RAD_TO_INDEX)) + QUARTER_TURN) & TABLE_MASK];
    }

    /** Normalizes {@code degrees} into {@code [-180, 180)}. */
    @ZeroAlloc
    public static float normalizeAngle(float degrees) {
        float mod = degrees % 360.0F;
        if (mod >= 180.0F) {
            mod -= 360.0F;
        } else if (mod < -180.0F) {
            mod += 360.0F;
        }
        return mod;
    }

    /** Returns the shortest signed angular delta in {@code [-180, 180)} from {@code fromDeg} to {@code toDeg}. */
    @ZeroAlloc
    public static float angleDelta(float fromDeg, float toDeg) {
        return normalizeAngle(toDeg - fromDeg);
    }

    /** Projects a horizontal local {@code (right, forward)} offset to world X given {@code sin(yaw)} and {@code cos(yaw)}. */
    @ZeroAlloc
    public static double localToWorldX(double sinYaw, double cosYaw, double right, double forward) {
        return -cosYaw * right - sinYaw * forward;
    }

    /** Projects a horizontal local {@code (right, forward)} offset to world Z given {@code sin(yaw)} and {@code cos(yaw)}. */
    @ZeroAlloc
    public static double localToWorldZ(double sinYaw, double cosYaw, double right, double forward) {
        return -sinYaw * right + cosYaw * forward;
    }
}

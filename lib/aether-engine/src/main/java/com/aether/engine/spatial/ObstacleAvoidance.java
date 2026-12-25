package com.aether.engine.spatial;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;

/**
 * Primitive 8-ray horizontal and floor/ceiling obstacle steering plus line-of-sight
 * checks and safe spiral teleport resolution.
 */
@HotPath
public final class ObstacleAvoidance {

    /** Voxel passability query invoked on hot navigation paths. */
    @FunctionalInterface
    public interface PassabilityGrid {
        boolean isPassable(int x, int y, int z);
    }

    private static final double[][] HORIZONTAL_PROBES = {
            {1.0D, 0.0D}, {-1.0D, 0.0D}, {0.0D, 1.0D}, {0.0D, -1.0D},
            {0.7071D, 0.7071D}, {0.7071D, -0.7071D}, {-0.7071D, 0.7071D}, {-0.7071D, -0.7071D}
    };

    private ObstacleAvoidance() {}

    /** Writes a repulsion steering force vector into {@code outForce[0..2]}. */
    @ZeroAlloc
    public static void computeAvoidanceForce(
            PassabilityGrid grid, double x, double y, double z,
            double probeRadius, double strength, double[] outForce
    ) {
        double fx = 0.0D;
        double fy = 0.0D;
        double fz = 0.0D;
        int cy = (int) Math.floor(y);
        for (int i = 0; i < HORIZONTAL_PROBES.length; i++) {
            double[] dir = HORIZONTAL_PROBES[i];
            int px = (int) Math.floor(x + dir[0] * probeRadius);
            int pz = (int) Math.floor(z + dir[1] * probeRadius);
            if (!grid.isPassable(px, cy, pz)) {
                fx -= dir[0] * strength;
                fz -= dir[1] * strength;
            }
        }
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        boolean floorBlocked = !grid.isPassable(bx, (int) Math.floor(y - 0.45D), bz);
        boolean ceilBlocked = !grid.isPassable(bx, (int) Math.floor(y + 0.75D), bz);
        if (floorBlocked && !ceilBlocked) {
            fy += strength * 0.9D;
        } else if (ceilBlocked && !floorBlocked) {
            fy -= strength * 0.75D;
        }
        outForce[0] = fx;
        outForce[1] = fy;
        outForce[2] = fz;
    }

    /** Tests the actual movement segment against the published shapes. */
    @ZeroAlloc
    public static boolean hasLineOfSight(
            FlightSpace grid, double fx, double fy, double fz, double tx, double ty, double tz
    ) {
        return grid.clear(fx, fy, fz, tx, ty, tz);
    }

    /** Finds a nearby passable point around {@code (baseX, baseY, baseZ)} into {@code outXyz[0..2]}. */
    @ZeroAlloc
    public static boolean findSafeSpiralPoint(
            FlightSpace grid, double baseX, double baseY, double baseZ, double[] outXyz
    ) {
        int by = (int) Math.floor(baseY);
        if (grid.clear(baseX, baseY, baseZ, baseX, baseY, baseZ)) {
            outXyz[0] = baseX;
            outXyz[1] = baseY;
            outXyz[2] = baseZ;
            return true;
        }
        int bx = (int) Math.floor(baseX);
        int bz = (int) Math.floor(baseZ);
        for (int dy = 0; dy <= 2; dy++) {
            for (int r = 1; r <= 2; r++) {
                if (scanRing(grid, bx, by + dy, bz, r, outXyz)) {
                    return true;
                }
            }
        }
        outXyz[0] = baseX;
        outXyz[1] = baseY;
        outXyz[2] = baseZ;
        return false;
    }

    @ZeroAlloc
    private static boolean scanRing(
            FlightSpace grid, int bx, int ty, int bz, int r, double[] outXyz
    ) {
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (Math.abs(dx) != r && Math.abs(dz) != r) {
                    continue;
                }
                int tx = bx + dx;
                int tz = bz + dz;
                if (grid.clear(tx + 0.5, ty + 0.2, tz + 0.5, tx + 0.5, ty + 0.2, tz + 0.5)) {
                    outXyz[0] = tx + 0.5D;
                    outXyz[1] = ty + 0.2D;
                    outXyz[2] = tz + 0.5D;
                    return true;
                }
            }
        }
        return false;
    }
}

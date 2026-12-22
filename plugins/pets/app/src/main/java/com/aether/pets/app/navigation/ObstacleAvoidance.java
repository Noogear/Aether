package com.aether.pets.app.navigation;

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

    /** Steps along the segment checking passability without allocating intermediate vectors. */
    @ZeroAlloc
    public static boolean hasLineOfSight(
            PassabilityGrid grid, double fx, double fy, double fz, double tx, double ty, double tz
    ) {
        double dx = tx - fx;
        double dy = ty - fy;
        double dz = tz - fz;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 0.5D) {
            return true;
        }
        int steps = Math.min(32, (int) Math.ceil(len * 2.0D));
        double inv = 1.0D / steps;
        double sx = dx * inv;
        double sy = dy * inv;
        double sz = dz * inv;
        double cx = fx;
        double cy = fy;
        double cz = fz;
        for (int i = 1; i < steps; i++) {
            cx += sx;
            cy += sy;
            cz += sz;
            if (!grid.isPassable((int) Math.floor(cx), (int) Math.floor(cy), (int) Math.floor(cz))) {
                return false;
            }
        }
        return true;
    }

    /** Finds a nearby passable point around {@code (baseX, baseY, baseZ)} into {@code outXyz[0..2]}. */
    @ZeroAlloc
    public static boolean findSafeSpiralPoint(
            PassabilityGrid grid, double baseX, double baseY, double baseZ, double[] outXyz
    ) {
        int by = (int) Math.floor(baseY);
        if (grid.isPassable((int) Math.floor(baseX), by, (int) Math.floor(baseZ))) {
            outXyz[0] = baseX;
            outXyz[1] = baseY;
            outXyz[2] = baseZ;
            return true;
        }
        for (int dy = 0; dy <= 2; dy++) {
            for (int r = 1; r <= 2; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.abs(dx) != r && Math.abs(dz) != r) {
                            continue;
                        }
                        int tx = (int) Math.floor(baseX) + dx;
                        int ty = by + dy;
                        int tz = (int) Math.floor(baseZ) + dz;
                        if (grid.isPassable(tx, ty, tz)) {
                            outXyz[0] = tx + 0.5D;
                            outXyz[1] = ty + 0.2D;
                            outXyz[2] = tz + 0.5D;
                            return true;
                        }
                    }
                }
            }
        }
        outXyz[0] = baseX;
        outXyz[1] = baseY;
        outXyz[2] = baseZ;
        return false;
    }
}

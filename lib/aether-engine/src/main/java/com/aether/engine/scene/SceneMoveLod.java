package com.aether.engine.scene;

/**
 * Distance-tiered movement update LOD policy reducing remote anchor broadcast frequency
 * while preserving full-rate updates for nearby viewers and optional scene owners.
 *
 * @param nearRadiusBlocks radius within which viewers receive every movement tick
 * @param farIntervalTicks number of movement steps between cumulative updates for far viewers
 * @param exemptOwner      when {@code true}, the scene's owner always receives near-tier updates
 */
public record SceneMoveLod(double nearRadiusBlocks, int farIntervalTicks, boolean exemptOwner) {

    private static final double TIER_HYSTERESIS_BLOCKS = 2.0D;

    /** Disables distance-tiered movement LOD so all viewers receive every update. */
    public static final SceneMoveLod NONE = new SceneMoveLod(Double.POSITIVE_INFINITY, 1, true);

    public SceneMoveLod {
        if (farIntervalTicks < 1) {
            throw new IllegalArgumentException("farIntervalTicks must be >= 1: " + farIntervalTicks);
        }
        if (farIntervalTicks > 1 && (!Double.isFinite(nearRadiusBlocks) || nearRadiusBlocks < 1.0D)) {
            throw new IllegalArgumentException("nearRadiusBlocks must be finite and >= 1.0: " + nearRadiusBlocks);
        }
        if (farIntervalTicks == 1 && (Double.isNaN(nearRadiusBlocks) || nearRadiusBlocks < 1.0D)) {
            throw new IllegalArgumentException("nearRadiusBlocks must be >= 1.0: " + nearRadiusBlocks);
        }
    }

    /** Returns whether far-tier movement throttling is active. */
    public boolean isEnabled() {
        return farIntervalTicks > 1;
    }

    double nearRadiusSq() {
        return nearRadiusBlocks * nearRadiusBlocks;
    }

    double farExitRadiusSq() {
        double exit = nearRadiusBlocks + TIER_HYSTERESIS_BLOCKS;
        return exit * exit;
    }
}

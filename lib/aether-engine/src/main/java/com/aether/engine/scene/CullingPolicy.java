package com.aether.engine.scene;

/**
 * Per-scene viewer culling policy evaluated during proximity discovery and visibility refreshes.
 */
public enum CullingPolicy {
    /** Skips distance and occlusion checks, keeping only chunk residency and visibility filter guards. */
    NONE,
    /** Applies horizontal radius culling with exit hysteresis (default policy). */
    DISTANCE_ONLY,
    /** Applies horizontal radius culling plus bounded 3D DDA ray-occlusion culling. */
    OCCLUSION_DDA
}

package com.aether.core.math;

import com.aether.core.config.YamlCodec;

/** Finite floating-point interval sampled from mixed bits. */
public record FloatRange(float min, float max) {
    public FloatRange {
        if (!Float.isFinite(min) || !Float.isFinite(max) || max < min) {
            throw new IllegalArgumentException("Invalid FloatRange: " + min + ".." + max);
        }
    }

    public static FloatRange fixed(float value) { return new FloatRange(value, value); }
    public boolean isFixed() { return min == max; }

    public float sample(long seed) {
        if (isFixed()) return min;
        float span = max - min;
        if (!Float.isFinite(span)) return (float) (min + SeedMath.unit(seed) * ((double) max - min));
        return Math.min(max, min + (float) (SeedMath.unit(seed) * span));
    }

    public static YamlCodec<FloatRange> codec(float lower, float upper) {
        return YamlCodec.range(YamlCodec.floatRange(lower, upper), FloatRange::new);
    }
}

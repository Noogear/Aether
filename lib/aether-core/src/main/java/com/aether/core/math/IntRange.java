package com.aether.core.math;

import com.aether.core.config.YamlCodec;

/** Inclusive integer interval with stable sampling from mixed bits. */
public record IntRange(int min, int max) {
    public static final IntRange ZERO = fixed(0);
    public static final IntRange ONE = fixed(1);

    public IntRange {
        if (max < min) throw new IllegalArgumentException("IntRange max < min: " + min + ".." + max);
    }

    public static IntRange fixed(int value) { return new IntRange(value, value); }
    public boolean isFixed() { return min == max; }

    public int sample(long seed) {
        if (isFixed()) return min;
        return (int) (min + Math.floorMod(Long.hashCode(seed), (long) max - min + 1));
    }

    public static YamlCodec<IntRange> codec(int lower, int upper) {
        return YamlCodec.range(YamlCodec.intRange(lower, upper), IntRange::new);
    }
}

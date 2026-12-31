package com.aether.core.math;

/** Stateless operations for repeatable rolls from previously selected seeds. */
public final class SeedMath {
    private SeedMath() {}

    /** First SplitMix64 output for a stream initialized with the supplied seed. */
    public static long mix(long seed) {
        long z = seed + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Maps the upper 53 bits to {@code [0, 1)} without another mixing step. */
    public static double unit(long bits) {
        return (bits >>> 11) * 0x1.0p-53;
    }
}

package com.aether.shop.domain;

/** 24 小时时间衰减指数移动平均器，仅用于在线人数等低频展示与定价背景采样。 */
public final class TimeDecayedEma {
    private static final double WINDOW_MS = 24.0 * 3_600_000L;
    private double average;
    private long sampleAt = Long.MIN_VALUE;

    /** 按时间戳推进一次采样；遇到时钟回拨或重复时间点时保持原均值不变。 */
    public synchronized double sample(long now, int value) {
        if (value < 0) throw new IllegalArgumentException("Negative sample value");
        if (now <= sampleAt) return average;
        if (sampleAt == Long.MIN_VALUE) average = value;
        else average += (value - average) * -Math.expm1((sampleAt - (double) now) / WINDOW_MS);
        sampleAt = now;
        return average;
    }
}

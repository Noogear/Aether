package com.aether.shop.domain;

import java.util.Arrays;

/** 仅用于展示。首个自然小时按剩余时长估算，报价和限额均读取独立的持久化计数。 */
public final class PoolMetricsRing {
    private static final long HOUR = 3_600_000L;
    private final long[] hours = new long[25];
    private final long[] bought = new long[25];
    private final long[] sold = new long[25];
    private long latest = Long.MIN_VALUE;
    private double average;
    private long sampleAt = Long.MIN_VALUE;

    public PoolMetricsRing() {
        Arrays.fill(hours, Long.MIN_VALUE);
    }

    public synchronized void add(long now, boolean buy, long quantity) {
        if (quantity <= 0) throw new IllegalArgumentException("Invalid quantity");
        long hour = Math.floorDiv(now, HOUR);
        if (hour < latest && hour < latest - 24) return;
        latest = Math.max(latest, hour);
        int index = Math.floorMod(hour, hours.length);
        if (hours[index] != hour) {
            hours[index] = hour;
            bought[index] = 0;
            sold[index] = 0;
        }
        long[] values = buy ? bought : sold;
        values[index] = com.aether.core.math.MoneyMath128.saturatingAdd(values[index], quantity);
    }

    public synchronized double volume(long now, boolean buy) {
        long current = Math.floorDiv(now, HOUR);
        double sum = 0;
        for (int i = 0; i < hours.length; i++) {
            if (hours[i] < current - 24 || hours[i] > current) continue;
            double weight = hours[i] == current - 24 ? 1.0 - Math.floorMod(now, HOUR) / (double) HOUR : 1;
            sum += (buy ? bought[i] : sold[i]) * weight;
        }
        return sum;
    }

    public synchronized double sample(long now, int players) {
        if (players < 0) throw new IllegalArgumentException("Negative player count");
        if (now <= sampleAt) return average;
        if (sampleAt == Long.MIN_VALUE) average = players;
        else average += (players - average) * -Math.expm1((sampleAt - (double) now) / (24 * HOUR));
        sampleAt = now;
        return average;
    }
}

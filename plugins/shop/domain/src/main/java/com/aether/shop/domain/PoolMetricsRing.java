package com.aether.shop.domain;

import com.aether.core.math.MoneyMath128;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 仅用于展示的 24 小时成交环形统计。报价与限额一律读取独立的持久化计数。 */
public final class PoolMetricsRing {
    private static final long HOUR = 3_600_000L;
    private final long[] hours = new long[25];
    private final long[] bought = new long[25];
    private final long[] sold = new long[25];
    private long latest = Long.MIN_VALUE;

    /** 单个等宽时间分桶的买卖成交量与归一化高度等级（{@code 0..levels-1}）。 */
    public record Bucket(long bought, long sold, int level) {
        public long total() { return MoneyMath128.saturatingAdd(bought, sold); }
    }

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
        values[index] = MoneyMath128.saturatingAdd(values[index], quantity);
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

    /** 汇总最近 24 小时按等宽分桶的纯数据快照，调用方可自由渲染为终端或 MiniMessage 走势图。 */
    public synchronized List<Bucket> buckets(long now, int columns, int levels) {
        if (columns < 1 || columns > 24 || 24 % columns != 0 || levels < 2) {
            throw new IllegalArgumentException("Invalid bucket grid");
        }
        long current = Math.floorDiv(now, HOUR);
        int span = 24 / columns;
        long[] buyCols = new long[columns];
        long[] sellCols = new long[columns];
        long peak = 0;
        for (int c = 0; c < columns; c++) {
            long start = current - 23L + (long) c * span;
            for (int h = 0; h < span; h++) {
                long hour = start + h;
                int idx = Math.floorMod(hour, hours.length);
                if (hours[idx] != hour) continue;
                buyCols[c] = MoneyMath128.saturatingAdd(buyCols[c], bought[idx]);
                sellCols[c] = MoneyMath128.saturatingAdd(sellCols[c], sold[idx]);
            }
            peak = Math.max(peak, MoneyMath128.saturatingAdd(buyCols[c], sellCols[c]));
        }
        var result = new ArrayList<Bucket>(columns);
        int top = levels - 1;
        for (int c = 0; c < columns; c++) {
            long total = MoneyMath128.saturatingAdd(buyCols[c], sellCols[c]);
            int level = total == 0 || peak == 0 ? 0
                    : (int) Math.min(top, MoneyMath128.multiplyDiv(total, top, peak, MoneyMath128.Rounding.CEIL));
            result.add(new Bucket(buyCols[c], sellCols[c], level));
        }
        return List.copyOf(result);
    }
}

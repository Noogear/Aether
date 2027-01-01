package com.aether.shop.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.BitSet;

/** 数字形式的五列或六列计划。跳过不存在的当地时间，回拨重叠的两个时刻独立生效。 */
final class CronWindow implements RotationWindow {
    private final ZoneId zone;
    private final BitSet days, months, weekdays;
    private final BitSet seconds = new BitSet(86_400);
    private volatile Period current = new Period(Long.MIN_VALUE, Long.MIN_VALUE + 1);

    CronWindow(String spec, ZoneId zone) {
        this.zone = zone;
        String[] fields = spec.split("\\s+");
        int offset = fields.length - 5;
        if (offset != 0 && offset != 1) throw new IllegalArgumentException("Expected five or six cron fields");
        var second = field(offset == 1 ? fields[0] : "0", 0, 59);
        var minute = field(fields[offset], 0, 59);
        var hour = field(fields[offset + 1], 0, 23);
        days = field(fields[offset + 2], 1, 31);
        months = field(fields[offset + 3], 1, 12);
        weekdays = field(fields[offset + 4], 0, 7);
        if (weekdays.get(7)) weekdays.set(0);
        for (int i = 0; i < 86400; i++) {
            if (second.get(i % 60) && minute.get(i / 60 % 60) && hour.get(i / 3600)) seconds.set(i);
        }
    }

    private static BitSet field(String raw, int min, int max) {
        var bits = new BitSet();
        for (String part : raw.split(",", -1)) {
            var pair = part.split("/", -1);
            if (pair.length > 2) throw new IllegalArgumentException(raw);
            int step = pair.length == 2 ? Integer.parseInt(pair[1]) : 1;
            if (step <= 0 || step > max + 1) throw new IllegalArgumentException(raw);
            var range = pair[0].split("-", -1);
            if (range.length > 2) throw new IllegalArgumentException(raw);
            int low = pair[0].equals("*") ? min : Integer.parseInt(range[0]);
            int high = upper(pair, range, low, max);
            if (low < min || high > max || low > high) throw new IllegalArgumentException(raw);
            for (int i = low; i <= high; i += step) bits.set(i);
        }
        return bits;
    }

    private static int upper(String[] pair, String[] range, int low, int max) {
        if (range.length == 2) return Integer.parseInt(range[1]);
        return pair[0].equals("*") || pair.length == 2 ? max : low;
    }

    @Override public Period at(long now) {
        var cached = current;
        if (now >= cached.start() && now < cached.end()) return cached;
        var date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        var period = new Period(find(date, now, false), find(date, now, true));
        current = period;
        return period;
    }

    private long find(LocalDate day, long now, boolean next) {
        // 28 年覆盖闰日与星期组合，跨非闰世纪时再允许一个周期。
        for (int i = 0; i <= 56 * 366; i++, day = day.plusDays(next ? 1 : -1)) {
            if (!months.get(day.getMonthValue()) || !days.get(day.getDayOfMonth())
                    || !weekdays.get(day.getDayOfWeek().getValue() % 7)) continue;
            long matched = occurrence(day, now, next);
            if (matched != Long.MIN_VALUE) return matched;
        }
        throw new IllegalArgumentException("No occurrence within calendar cycle");
    }

    private long occurrence(LocalDate day, long now, boolean next) {
        long start = day.atStartOfDay(zone).toEpochSecond();
        long end = day.plusDays(1).atStartOfDay(zone).toEpochSecond();
        long candidate = next ? Math.max(start, Math.floorDiv(now, 1000) + 1)
                : Math.min(end - 1, Math.floorDiv(now, 1000));
        while (candidate >= start && candidate < end) {
            var local = LocalTime.ofInstant(Instant.ofEpochSecond(candidate), zone);
            int point = local.toSecondOfDay();
            int match = next ? seconds.nextSetBit(point) : seconds.previousSetBit(point);
            if (match == point) return Math.multiplyExact(candidate, 1000L);
            if (end - start == 86400) {
                if (match >= 0) return Math.multiplyExact(start + match, 1000L);
                break;
            }
            candidate += next ? 1 : -1;
        }
        return Long.MIN_VALUE;
    }
}

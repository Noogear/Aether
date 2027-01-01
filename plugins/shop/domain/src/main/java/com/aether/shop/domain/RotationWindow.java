package com.aether.shop.domain;

import com.aether.core.math.UnitParser;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

/** 窗口使用起始时间作持久化键，结束时刻不属于当前窗口。 */
public interface RotationWindow {
    /** 交易确认及延后提交均核对同一截止时间。 */
    record Period(long start, long end) {
        public Period {
            if (end <= start) throw new IllegalArgumentException("Empty window");
        }
    }

    Period at(long now);

    static RotationWindow parse(String value, ZoneId zone) {
        Objects.requireNonNull(zone);
        if (value.equals("daily")) return now -> {
            var day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
            return new Period(day.atStartOfDay(zone).toInstant().toEpochMilli(),
                    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli());
        };
        if (value.startsWith("cron:")) return new CronWindow(value.substring(5).strip(), zone);
        long millis = UnitParser.parseDuration(value).toMillis();
        if (millis <= 0) throw new IllegalArgumentException("Window must be positive");
        return now -> {
            long start = Math.subtractExact(now, Math.floorMod(now, millis));
            return new Period(start, Math.addExact(start, millis));
        };
    }
}

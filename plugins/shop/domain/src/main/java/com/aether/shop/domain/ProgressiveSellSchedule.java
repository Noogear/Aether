package com.aether.shop.domain;

import com.aether.core.math.MoneyMath128;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.function.ObjLongConsumer;

import static com.aether.core.math.MoneyMath128.Rounding.FLOOR;

/** 档位以衰减前主币最小单位累计，未支付部分可按各档兑换率折为副币。 */
public record ProgressiveSellSchedule(String primary, int scale, List<Bracket> brackets) {
    /** ratePpm 表示一个完整主币对应多少百万分之一完整副币；不产生副币溢出时 overflow 为 null 且 ratePpm 为 0。 */
    public record Bracket(long until, int retainPpm, @Nullable String overflow, int scale, int ratePpm) {
        public Bracket {
            MoneyMath128.pow10(scale);
            if (until <= 0 || retainPpm < 0 || retainPpm > MoneyMath128.PPM_ONE || ratePpm < 0
                    || (overflow == null) != (ratePpm == 0)
                    || (overflow != null && overflow.isBlank())) {
                throw new IllegalArgumentException("Invalid bracket");
            }
        }
    }

    public ProgressiveSellSchedule {
        Objects.requireNonNull(primary, "primary");
        MoneyMath128.pow10(scale);
        brackets = List.copyOf(brackets);
        long last = 0;
        for (var bracket : brackets) {
            if (bracket.until() <= last || primary.equals(bracket.overflow())) throw new IllegalArgumentException("Invalid tier");
            last = bracket.until();
        }
        if (last != Long.MAX_VALUE) throw new IllegalArgumentException("Missing unbounded final bracket");
    }

    public long apply(long used, long gross, ObjLongConsumer<String> overflow) {
        if (gross <= 0 || used < 0) throw new IllegalArgumentException("Invalid sell amount");
        long end = Math.addExact(used, gross);
        long retained = 0;
        long divisor = Math.multiplyExact(MoneyMath128.pow10(scale), MoneyMath128.PPM_ONE);
        for (var bracket : brackets) {
            if (used >= bracket.until()) continue;
            long part = Math.min(end, bracket.until()) - used;
            long keep = MoneyMath128.multiplyPpm(part, bracket.retainPpm(), FLOOR);
            retained += keep;
            if (bracket.ratePpm() != 0) {
                long multiplier = Math.multiplyExact(MoneyMath128.pow10(bracket.scale()), bracket.ratePpm());
                long other = MoneyMath128.multiplyDiv(part - keep, multiplier, divisor, FLOOR);
                if (other != 0) overflow.accept(Objects.requireNonNull(bracket.overflow()), other);
            }
            used += part;
            if (used == end) break;
        }
        return retained;
    }
}

package com.aether.shop.app;

import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyId;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.function.IntFunction;

/** 纯数学二分收紧器：当外部调价导致买卖价差倒挂时，收敛到最大合法不倒挂倍率。 */
final class SpreadClamp {
    private SpreadClamp() {}

    static int clamp(IntFunction<@Nullable Map<CurrencyId, Long>> pricer, Map<CurrencyId, Long> opposite,
                     boolean buying, int factor) {
        if (buying) {
            if (factor >= MoneyMath128.BPS_ONE) return factor;
            int lo = factor, hi = MoneyMath128.BPS_ONE;
            while (lo < hi) {
                int mid = lo + ((hi - lo) >>> 1);
                var candidate = pricer.apply(mid);
                if (candidate == null || ShopCatalog.spreadInverted(opposite, candidate)) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        }
        if (factor <= MoneyMath128.BPS_ONE) return factor;
        int lo = MoneyMath128.BPS_ONE, hi = factor;
        while (lo < hi) {
            int mid = lo + ((hi - lo + 1) >>> 1);
            var candidate = pricer.apply(mid);
            if (candidate == null || ShopCatalog.spreadInverted(candidate, opposite)) hi = mid - 1;
            else lo = mid;
        }
        return lo;
    }
}

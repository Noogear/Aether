package com.aether.shop.domain;

import java.util.function.IntPredicate;

/** 在数量前缀合法的前提下二分求解，例如库存、额度或钱包余额限制。 */
public final class MaxSellSolver {
    private MaxSellSolver() {}

    public static int maximum(int upper, IntPredicate allowed) {
        if (upper < 0) throw new IllegalArgumentException("Invalid quantity");
        int low = 0;
        while (low < upper) {
            int mid = low + ((upper - low + 1) >>> 1);
            if (allowed.test(mid)) low = mid;
            else upper = mid - 1;
        }
        return low;
    }
}

package com.aether.sky.addon.bank;

import com.aether.gameplay.economy.MoneyMath128;
import com.aether.sky.api.SkyProblem;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class BankMath {
    record Share(UUID member, long amount) {}
    private BankMath() {}

    static List<Share> split(long amount, List<Share> weights) {
        if (amount <= 0) throw new SkyProblem("addons.amount");
        var total = BigInteger.ZERO;
        for (Share share : weights) if (share.amount > 0) total = total.add(BigInteger.valueOf(share.amount));
        if (total.signum() == 0) throw new SkyProblem("addons.no-weight");
        var result = new ArrayList<Share>();
        long distributed = 0;
        var prefix = BigInteger.ZERO;
        for (Share share : weights) {
            if (share.amount <= 0) continue;
            prefix = prefix.add(BigInteger.valueOf(share.amount));
            long target = prefix.multiply(BigInteger.valueOf(amount)).divide(total).longValueExact();
            if (target > distributed) result.add(new Share(share.member, target - distributed));
            distributed = target;
        }
        return result;
    }

    static long portion(long amount, int ppm) {
        if (ppm < 0 || ppm > MoneyMath128.PPM_ONE) throw new IllegalArgumentException("Invalid rate");
        return MoneyMath128.multiplyPpm(amount, ppm, MoneyMath128.Rounding.FLOOR);
    }
}

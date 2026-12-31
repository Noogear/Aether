package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionProgram;
import com.aether.sky.addon.oneblock.OneBlockExpressions.Expr;
import com.aether.sky.addon.oneblock.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.OneBlockRewards.Price;
import org.jspecify.annotations.Nullable;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.OneBlockGame.Stat.*;

/** Level-based upgrade with optional probability enhance, unified when/cap/chance keys, and pruned validation. */
record OneBlockUpgrade(
        String id, int slot, int artisan, Expr unlocked, Expr max, Price[] prices,
        @Nullable Enhancement enhance, @Nullable ActionProgram actions, long salt
) {
    record Enhancement(Expr chance, Expr gain, int threshold, @Nullable ActionProgram onSuccess, @Nullable ActionProgram onFail) {}

    static OneBlockUpgrade compile(String id, YamlSection y, OneBlockExpressions math, int rankCap) {
        named(y, "when", "cap", "cost", "enhance", "triggers", "modifiers", "actions");
        if (y.contains("enhance") && y.contains("actions")) {
            throw error(y, "actions", "含 enhance 的升级请使用 enhance.on-success / on-fail，禁止同时声明顶层 actions");
        }
        var limit = math.read(y, "cap", R);
        var unlocked = math.optional(y, "when", "1", HOLDER);
        Price[] prices = OneBlockRewards.prices(math, y, "cost", false, R | LEVEL | LIVE | GOAL);
        Enhancement enhancement = y.contains("enhance") ? enhancement(y.section("enhance"), math) : null;
        var card = new OneBlockUpgrade(
                id, math.symbols.slot("upgrade." + id), math.symbols.slot("upgrade." + id + ".pity"),
                unlocked, limit, prices, enhancement, OneBlockRewards.actions(y, "actions"),
                OneBlockProgress.splitMix64(id.hashCode())
        );
        card.validate(y, rankCap);
        return card;
    }

    private static Enhancement enhancement(YamlSection y, OneBlockExpressions math) {
        keys(y, "chance", "pity", "on-success", "on-fail");
        var pity = y.section("pity");
        keys(pity, "cap", "gain");
        return new Enhancement(
                math.read(y, "chance", R | LEVEL),
                math.read(pity, "gain", R | LEVEL | RATE),
                number(pity, "cap", 1, 1000000),
                OneBlockRewards.actions(y, "on-success"),
                OneBlockRewards.actions(y, "on-fail")
        );
    }

    private void validate(YamlSection y, int rankCap) {
        var f = new Frame(null);
        int maxRank = (max.inputs() & R) != 0 || isRanked() ? rankCap : 0;
        int checked = 0;
        boolean ranked = isRanked();
        int step = computeRankStep(maxRank, f, ranked);
        for (int r = 0; r <= maxRank; r = nextSample(r, maxRank, step)) {
            f.rank = r;
            int ceiling = limit(f);
            for (f.level = ranked ? 0 : checked; f.level < ceiling; f.level++) validateLevel(y, f);
            checked = Math.max(checked, ceiling);
        }
    }

    private boolean isRanked() {
        boolean ranked = enhance != null && ((enhance.chance.inputs() | enhance.gain.inputs()) & R) != 0;
        for (var p : prices) ranked |= (p.amount().inputs() & R) != 0;
        return ranked;
    }

    private int computeRankStep(int maxRank, Frame f, boolean ranked) {
        if (!ranked || maxRank <= 200) return 1;
        f.rank = maxRank;
        int ceiling = Math.max(1, limit(f));
        long total = (long) maxRank * ceiling;
        return total <= 25000 ? 1 : (int) Math.max(1, total / 25000);
    }

    private static int nextSample(int current, int maxRank, int step) {
        if (current >= maxRank) return maxRank + 1;
        int stride = current < 100 ? 1 : step;
        return Math.min(maxRank, current + stride);
    }

    boolean requires(Price price, int rankCap) {
        if ((price.amount().inputs() & ~(R | LEVEL)) != 0) return true;
        var f = new Frame(null);
        int maxRank = ((max.inputs() | unlocked.inputs() | price.amount().inputs()) & R) == 0 ? 0 : rankCap;
        int step = computeRankStep(maxRank, f, (unlocked.inputs() | price.amount().inputs()) != 0);
        for (int r = 0; r <= maxRank; r = nextSample(r, maxRank, step)) {
            f.rank = r;
            int cap = limit(f);
            for (f.level = 0; f.level < cap; f.level++) {
                if (((unlocked.inputs() & ~(R | LEVEL)) != 0 || unlocked.test(f)) && price.amount().amount(f) > 0) return true;
            }
        }
        return false;
    }

    private void validateLevel(YamlSection y, Frame f) {
        for (var p : prices) if ((p.amount().inputs() & ~(R | LEVEL)) == 0) p.amount().amount(f);
        if (enhance == null) return;
        f.rate = enhance.chance.chance(f);
        if (enhance.gain.amount(f) < 1) throw error(y, "enhance", "强化失败必须增加保底");
    }

    int limit(Frame frame) {
        long value = max.amount(frame);
        if (value > 10000) throw new IllegalArgumentException(id + " 等级上限超出 10000");
        return (int) value;
    }

    Frame context(OneBlockGame j) {
        j.frame.level = Math.toIntExact(j.read(slot));
        return j.frame;
    }

    long pityPercent(OneBlockGame j) {
        return enhance == null ? 0 : Math.min(100, j.read(artisan) * 100 / enhance.threshold);
    }

    double chance(Frame f) {
        if (f.level >= limit(f)) return 0;
        return enhance == null || f.j.read(artisan) >= enhance.threshold ? 1 : enhance.chance.chance(f);
    }

    boolean apply(OneBlockGame j) {
        Frame f = context(j);
        if (f.level >= limit(f) || !unlocked.test(f)) return false;
        f.rate = chance(f);
        if (!OneBlockRewards.pay(f, prices)) return false;
        if (enhance != null) {
            j.add(ATTEMPTS, 1);
            if (j.roll(salt + j.get(ATTEMPTS)) >= f.rate) {
                j.write(artisan, Math.min(enhance.threshold, Math.addExact(j.read(artisan), enhance.gain.amount(f))));
                if (enhance.onFail != null) j.programs.add(enhance.onFail);
                return true;
            }
            j.write(artisan, 0);
            if (enhance.onSuccess != null) j.programs.add(enhance.onSuccess);
        }
        j.change(slot, 1);
        if (actions != null) j.programs.add(actions);
        return true;
    }
}

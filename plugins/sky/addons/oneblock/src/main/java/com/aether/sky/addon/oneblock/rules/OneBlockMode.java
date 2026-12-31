package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionProgram;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockSymbols.Asset;
import org.jspecify.annotations.Nullable;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;

/** Toggleable state mode (states.kind = per-block | per-run) with strict keys and action support. */
public record OneBlockMode(
        String id, int slot, int normal, int burstSlot, int budget, int channel,
        boolean billed, @Nullable Asset currency, Expr<Frame> unlock, Expr<Frame> limit, Expr<Frame> cost, Expr<Frame> window,
        @Nullable ActionProgram actions
) {
    public static OneBlockMode compile(String id, YamlSection y, OneBlockExpressions math, OneBlockWeights.Tags tags, int rankCap) {
        String kind = text(y, "kind");
        boolean paid = switch (kind) {
            case "per-block" -> true;
            case "per-run" -> false;
            default -> throw error(y, "kind", "模式类型仅支持 per-block 或 per-run");
        };
        if (paid) named(y, "when", "cap", "cost", "burst-when", "triggers", "modifiers", "actions");
        else named(y, "when", "cap", "triggers", "modifiers", "actions");
        if (paid && !y.contains("cost")) throw error(y, "cost", "per-block 必须声明 cost");
        Asset asset = null;
        Expr<Frame> price = math.compile(y, "cost", "0", R | LEVEL | BURST);
        if (paid) {
            var prices = OneBlockRewards.prices(math, y, "cost", false, R | LEVEL | BURST);
            if (prices.length != 1) throw error(y, "cost", "per-block 模式必须声明单一结算货币");
            asset = prices[0].asset();
            price = prices[0].amount();
        }
        String base = "state." + id;
        var mode = new OneBlockMode(
                id, math.symbols.slot(base),
                paid ? math.symbols.slot(base + ".normal") : Integer.MAX_VALUE,
                paid ? math.symbols.slot(base + ".burst") : Integer.MAX_VALUE,
                paid ? math.symbols.slot(base + ".budget") : Integer.MAX_VALUE,
                tags.register("cost." + id), paid, asset,
                math.optional(y, "when", "1", OneBlockExpressions.GAME),
                math.read(y, "cap", R), price, math.optional(y, "burst-when", "0", GAME), OneBlockRewards.actions(y, "actions")
        );
        mode.validate(y, rankCap);
        return mode;
    }

    private void validate(YamlSection y, int rankCap) {
        var f = new Frame(null);
        int maxRank = ((limit.inputs() | unlock.inputs() | cost.inputs()) & R) == 0 ? 0 : rankCap;
        for (int rank = 0; rank <= maxRank; rank++) {
            f.rank = rank;
            int max = maximum(f);
            if (!billed || (unlock.inputs() & ~R) == 0 && !unlock.test(f)) continue;
            for (f.level = 1; f.level <= max; f.level++) {
                f.burst = false;
                double normalCost = cost.eval(f);
                f.burst = true;
                double burstCost = cost.eval(f);
                if (Math.min(normalCost, burstCost) <= 0 || Math.max(normalCost, burstCost) > 100000000) {
                    throw error(y, "cost", "按块费用越界 R" + rank);
                }
            }
        }
    }

    public int maximum(Frame f) {
        long max = limit.amount(f);
        if (max > 64) throw new IllegalArgumentException("档位超过 64 " + id);
        return (int) max;
    }

    public boolean select(OneBlockGame j, int level, long authorized, boolean burst) {
        if (level < 0 || level > maximum(j.frame) || !unlock.test(j.frame)) return false;
        boolean ok = billed ? authorize(j, level, authorized, burst) : setRunMode(j, level, authorized, burst);
        if (ok && actions != null) j.programs.add(actions);
        return ok;
    }

    private boolean setRunMode(OneBlockGame j, int level, long authorized, boolean burst) {
        if (burst || j.get(OneBlockGame.Stat.PROGRESS) != 0 || authorized != 0) return false;
        j.write(slot, level);
        return true;
    }

    private boolean authorize(OneBlockGame j, int level, long authorized, boolean burst) {
        if (burst && !window.test(j.frame)) return false;
        if (authorized < 0 || authorized > currency.balance(j) || !currency.active()) return false;
        if (level == 0 && !burst) stop(j);
        else {
            j.write(burst ? burstSlot : normal, level);
            j.write(budget, authorized);
            j.write(slot, 0);
        }
        return true;
    }

    public void tick(OneBlockGame j, boolean burst) {
        if (!unlock.test(j.frame)) {
            j.write(slot, 0);
            return;
        }
        if (!burst && j.read(burstSlot) > 0) j.write(burstSlot, 0);
        int tier = (int) j.read(burst && j.read(burstSlot) > 0 ? burstSlot : normal);
        if (tier == 0 || charge(j, tier, burst)) j.write(slot, tier);
    }

    public long price(OneBlockGame j, int tier, boolean burst) {
        if (tier == 0) return 0;
        var f = j.frame;
        boolean previous = f.burst;
        int level = f.level;
        double unit;
        try {
            f.burst = burst;
            f.level = tier;
            unit = cost.eval(f) * j.stats(f.role).target(OneBlockEffects.Channel.COST_MULTIPLIER, channel, 1);
        } finally {
            f.burst = previous;
            f.level = level;
        }
        if (unit <= 0 || unit > 1000000000) throw new IllegalArgumentException("Invalid price for " + id);
        return Math.max(1, Math.round(unit));
    }

    public boolean charge(OneBlockGame j, int tier, boolean burst) {
        long unit = price(j, tier, burst);
        if (unit <= j.read(budget) && currency.pay(j, unit)) {
            j.change(budget, -unit);
            return true;
        }
        stop(j);
        return false;
    }

    public void stop(OneBlockGame j) {
        j.write(slot, 0);
        if (!billed) return;
        j.write(budget, 0);
        j.write(normal, 0);
        j.write(burstSlot, 0);
    }
}

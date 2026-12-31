package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionProgram;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Grant;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Price;
import org.jspecify.annotations.Nullable;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;

/** Single/batch transaction recipe (upgrades.kind = recipe); gate status is read via gate.open in when:. */
public record OneBlockRecipe(
        int slot, Expr<Frame> when, int max, Price[] prices, Grant[] rewards,
        boolean shared, boolean usesGate, @Nullable ActionProgram actions
) {
    public static OneBlockRecipe compile(YamlSection y, OneBlockExpressions math, int slot) {
        named(y, "when", "cap", "cost", "grants", "actions", "modifiers", "triggers");
        var prices = y.contains("cost") ? OneBlockRewards.prices(math, y, "cost", true) : new Price[0];
        var rewards = OneBlockRewards.rewards(math, y, "grants", HOLDER | ROLL | SHARED);
        if (rewards.length == 0) throw error(y, "", "交易缺少产出");
        boolean shared = false;
        for (var p : prices) shared |= p.asset().shared();
        var when = math.optional(y, "when", "1", HOLDER | SHARED);
        int inputs = when.inputs();
        for (var g : rewards) {
            shared |= g.shared();
            inputs |= g.inputs();
        }
        return new OneBlockRecipe(
                slot, when,
                OneBlockServices.optional(y, "cap", 1, 100000, 1),
                prices, rewards, shared || (inputs & SHARED) != 0, (inputs & GATE) != 0, OneBlockRewards.actions(y, "actions")
        );
    }

    private boolean payable(OneBlockGame j) {
        for (var p : prices) if (p.amount().amount(j.frame) == 0) return false;
        return OneBlockRewards.pay(j.frame, prices);
    }

    public boolean apply(OneBlockGame j, int count) {
        if (count < 1 || count > max || shared && !j.sharedLoaded) return false;
        j.frame.level = count;
        if (!when.test(j.frame)) return false;
        j.frame.roll = j.roll(Math.addExact(j.read(slot), count));
        if (!OneBlockRewards.stage(j.frame, rewards) && prices.length > 0) return false;
        if (!payable(j)) return false;
        j.change(slot, count);
        OneBlockRewards.publish(j.frame, rewards.length);
        if (actions != null) j.programs.add(actions);
        OneBlockPipeline.advanceActs(j);
        return true;
    }
}

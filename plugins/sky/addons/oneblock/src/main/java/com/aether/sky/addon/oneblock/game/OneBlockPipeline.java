package com.aether.sky.addon.oneblock.game;

import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;

import static com.aether.sky.addon.oneblock.rules.OneBlockEffects.Channel.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockRewards.Event.*;

/** Internal OneBlock class {@code OneBlockPipeline}. */
public final class OneBlockPipeline {
    private OneBlockPipeline() {}

    public static float speed(OneBlockGame j, Role role) {
        return (float) Math.clamp(j.stats(role).value(MINING_SPEED, 1), 0.05, 100);
    }

    public static boolean mine(OneBlockGame j, Role role) {
        j.frame.role = role;
        if (!j.mineable(role)) throw new IllegalStateException("Inactive OneBlock");
        j.frame.before = 0;
        j.frame.gain = 0;
        j.frame.roll = 0;
        j.add(LIFETIME, 1);
        j.pendingDrops.clear();
        j.notice = null;
        j.noticeFx = null;
        j.programs.clear();
        if (j.rules.simpleMining) return progress(j, role, 1);
        boolean cycle = !j.vanilla();
        var m = j.rules.mechanics;
        j.frame.extraPity = 0;
        if (cycle && j.rules.tracks.firstAct && j.get(STARTED) == 0 && j.get(ACT) == 0 && j.get(PROGRESS) == 0) {
            j.set(STARTED, 1);
            m.startAct(j);
        }
        m.charge(j);
        var stats = j.stats(role);
        j.frame.statYield = stats.value(YIELD, 1);
        m.fire(BEFORE_MINE, j);
        int gain = cycle ? step(j, role) : 1;
        j.frame.before = j.get(PROGRESS);
        j.frame.gain = gain;
        boolean critical = progress(j, role, gain);
        m.fire(AFTER_MINE, j);
        int pity = Math.clamp(Math.round(j.stats(role).value(PITY_STEP, 1) + j.frame.extraPity), 1, 100000);
        critical |= m.draw(j, pity);
        if (j.inRealm(role) && finishRealm(j)) critical = true;
        critical |= j.rules.supplies.draw(j, role, gain);
        m.tick(j);
        advanceActs(j);
        return critical;
    }

    private static boolean locked(OneBlockGame j, Role role) {
        return switch (j.rules.tracks.stepLock) {
            case ROUND -> true;
            case OPENING -> role == Role.OVERWORLD && j.get(OW) < j.rules.route.openingLength();
            case NONE -> false;
        };
    }

    private static int step(OneBlockGame j, Role role) {
        if (j.rank() == 0 && locked(j, role)) return 1;
        var effects = j.stats(role);
        double base = 1;
        if (j.roll(17) < effects.value(CRIT_CHANCE, 0)) base += effects.value(CRIT_BONUS, 1);
        return Math.clamp((long) (effects.value(PROGRESS_STEP, base) + j.roll(12)), 1, 1000000);
    }

    private static boolean progress(OneBlockGame j, Role role, int gain) {
        long quota = j.rules.tracks.quota(role, j.rank());
        long old = j.progress(role);
        boolean last = old < quota && j.rules.route.last(j, role);
        j.add(switch (role) {
            case OVERWORLD -> OW;
            case NETHER -> NE;
            case END -> END_PROGRESS;
        }, gain);
        j.add(PROGRESS, gain);
        return j.rules.guarantees.advance(j, role, last, old < quota && old + gain >= quota);
    }

    public static void advanceActs(OneBlockGame j) {
        if (j.vanilla()) return;
        int total = j.acts();
        long crossed = Math.min(j.required(), j.get(PROGRESS)) * total / j.required();
        while (j.get(ACT) < crossed) {
            j.add(ACT, 1);
            j.add(DUE, 1);
            j.rules.mechanics.fire(ACT_COMPLETE, j);
            j.rules.mechanics.nextAct(j, j.get(ACT) < total);
        }
    }

    private static boolean finishRealm(OneBlockGame j) {
        if (j.get(LEFT) > 1) {
            j.add(LEFT, -1);
            return false;
        }
        j.rules.guarantees.clear(j);
        j.expedition.leave(j, true);
        j.set(LEFT, 0);
        j.set(REALM, 0);
        j.set(JUICED, 0);
        return true;
    }
}

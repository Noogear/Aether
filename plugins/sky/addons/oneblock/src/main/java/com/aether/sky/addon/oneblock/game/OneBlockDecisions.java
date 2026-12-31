package com.aether.sky.addon.oneblock.game;

import com.aether.sky.addon.oneblock.rules.OneBlockEffects;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.rules.OneBlockServices.Kind;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Internal OneBlock class {@code OneBlockDecisions}. */
public final class OneBlockDecisions {
    /** Internal OneBlock enum {@code Action}. */
    public enum Action {
        PATH, REBIRTH, CLAIM, COMPASS, UPGRADE, STATE, BURST, EVENT, CHALLENGE,
        CONTRIBUTE, SELL, BUY, WITHDRAW, OPEN, BADGE, ABANDON, WAVE, CANCEL, COLLECT, PAID;

        public boolean enabled(OneBlockPack r) {
            return switch (this) {
                case CANCEL, COLLECT, PAID, ABANDON, WAVE -> true;
                case OPEN, CONTRIBUTE -> r.on(Kind.GATE);
                case SELL, BUY -> r.on(Kind.MARKET);
                case WITHDRAW -> r.on(Kind.BRIDGE);
                case REBIRTH, PATH, COMPASS -> r.tracks.enabled;
                default -> true;
            };
        }
    }

    /** Internal OneBlock record {@code Choice}. */
    public record Choice(Action action, int amount, long value, Role role, String id) {
        public Choice(Action action, int amount, long value, Role role) { this(action, amount, value, role, ""); }
    }

    private OneBlockDecisions() {}

    public static boolean apply(OneBlockGame j, Choice c) {
        if (!c.action.enabled(j.rules) || c.amount < 0 || c.value < 0) return false;
        j.frame.role = c.role;
        if (!c.id.isEmpty()) return OneBlockActions.apply(j, c);
        return switch (c.action) {
            case PATH, COMPASS -> route(j, c);
            case REBIRTH -> rebirth(j, c.amount);
            case CLAIM -> claim(j);
            case BADGE -> visit(j);
            case ABANDON -> endTrial(j);
            case WAVE -> wave(j, c.amount);
            case CONTRIBUTE -> j.rules.portal.contribute(j, c.amount);
            case WITHDRAW -> withdraw(j, c.value);
            case PAID -> paid(j, c.value);
            default -> false;
        };
    }

    private static boolean route(OneBlockGame j, Choice c) {
        var route = j.rules.route;
        if (c.amount < 1 || c.amount > route.offers) return false;
        if (c.action == Action.PATH && route.selectable(j)) j.set(ROUTE, c.amount - 1);
        else if (c.action == Action.COMPASS && route.compass(j) && j.get(COMPASS) == 0) j.set(COMPASS, c.amount);
        else return false;
        return true;
    }

    private static boolean visit(OneBlockGame j) {
        if (j.get(PORTAL_BADGE) > 0) return false;
        j.set(PORTAL_BADGE, 1);
        j.rules.mechanics.fire(OneBlockRewards.Event.VISIT, j);
        return true;
    }

    private static boolean rebirth(OneBlockGame j, int home) {
        if (!j.ready()) return false;
        if (j.rules.route.chooseHome(j)) {
            if (home < 1 || home > j.rules.route.offers) return false;
            j.set(HOME, home);
        }
        claim(j);
        j.frame.statRebirthSouls = j.stats().value(OneBlockEffects.Channel.REBIRTH_SOULS, 1);
        j.rules.mechanics.fire(OneBlockRewards.Event.REBIRTH, j);
        j.add(RANK, 1);
        j.resetCycle();
        return true;
    }

    private static boolean claim(OneBlockGame j) {
        int due = j.n(DUE);
        boolean extra = j.rules.mechanics.claim(j);
        if (due == 0) return extra;
        j.frame.statActYield = j.stats().value(OneBlockEffects.Channel.ACT_YIELD, 1);
        j.add(CLAIMED, due);
        j.rules.mechanics.fire(OneBlockRewards.Event.CLAIM, j);
        j.set(DUE, 0);
        return true;
    }

    private static boolean wave(OneBlockGame j, int wave) {
        if (j.get(BOSS) == 0 || j.get(WAVE) != wave) return false;
        if (wave < j.waves()) {
            j.add(WAVE, 1);
            return true;
        }
        j.expedition.leave(j, true);
        OneBlockPipeline.advanceActs(j);
        return endTrial(j);
    }

    private static boolean endTrial(OneBlockGame j) {
        if (j.get(BOSS) == 0) return false;
        if (j.expedition != null) j.expedition.leave(j, false);
        j.set(WAVE, 0);
        j.set(BOSS, 0);
        j.set(CATALYST, 0);
        return true;
    }

    private static boolean withdraw(OneBlockGame j, long amount) {
        if (j.get(PAYOUT) != 0 || amount == 0 || amount > j.rules.services.withdrawLimit.amount(j.frame) || amount > j.get(COINS)) return false;
        j.add(COINS, -amount);
        j.set(PAYOUT, amount);
        j.add(TRANSFER, 1);
        return true;
    }

    private static boolean paid(OneBlockGame j, long transfer) {
        if (j.get(PAYOUT) == 0 || j.get(TRANSFER) != transfer) return false;
        j.add(EXPORTED, j.get(PAYOUT));
        j.set(PAYOUT, 0);
        return true;
    }
}

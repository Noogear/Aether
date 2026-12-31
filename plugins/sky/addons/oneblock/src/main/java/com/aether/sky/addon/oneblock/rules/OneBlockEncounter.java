package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionProgram;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.core.math.SeedMath;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Grant;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Price;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Random encounter (events.kind = random) with unified on / when / chance / cap / pity / gamble / particle / sound / actions keys. */
public record OneBlockEncounter(
        String id, int counter, int hits, int pending, long salt, Expr<Frame> when, Expr<Frame> base, Expr<Frame> cap,
        OneBlockRewards.Event event, Expr<Frame> chance, int hard, double @Nullable [] table,
        Grant[] grant, @Nullable Pool pool, @Nullable String notice, @Nullable ActionProgram actions,
        YamlFxCodec.Fx fx, boolean debug, Expr<Frame> active, Expr<Frame> pityActive
) {
    private static final Logger LOG = LoggerFactory.getLogger(OneBlockEncounter.class);

    /** Internal OneBlock record {@code Pool}. */
    public record Pool(Price[] prices, Expr<Frame> win, Grant[] success, Grant[] normal) {}

    public static OneBlockEncounter compile(String id, YamlSection y, OneBlockExpressions math) {
        named(y, "notice", "on", "when", "chance", "cap", "pity", "grants", "gamble", "actions", "particle", "sound");
        var pity = y.section("pity");
        keys(pity, "chance", "cap", "active-when");
        var plain = math.read(y, "chance", GAME);
        if (plain.inputs() == 0) plain.chance(new Frame(null));
        int hard = pity.isEmpty() ? 0 : number(pity, "cap", 1, 100000);
        var chance = hard == 0 ? plain : math.read(pity, "chance", GAME | K);
        var grants = OneBlockRewards.rewards(math, y, "grants",
                HOLDER | ROLL | (y.contains("on") && text(y, "on").equals("act-start") ? 0 : YIELD));
        mappings(y, "pity", "gamble");
        var event = parseEvent(y, grants);
        var actions = parseActions(y, event);
        var fx = OneBlockConfig.FX.decodeOrThrow(y);
        String prefix = "event." + id;
        return new OneBlockEncounter(
                id, math.symbols.slot(prefix + ".pity"), math.symbols.slot(prefix + ".hits"),
                math.symbols.slot(prefix + ".pool"), SeedMath.mix(id.hashCode()),
                math.optional(y, "when", "1", GAME), plain, math.optional(y, "cap", "2147483647", R),
                event, chance, hard, bake(chance, hard), grants,
                y.contains("gamble") ? pool(y.section("gamble"), math) : null,
                y.contains("notice") ? text(y, "notice") : null, actions, fx, flag(y, "debug", false), math.optional(y, "active-when", "1", GAME),
                math.optional(pity, "active-when", "1", GAME)
        );
    }

    private static OneBlockRewards.Event parseEvent(YamlSection y, Grant[] grants) {
        var event = y.contains("on") ? OneBlockRewards.parseEvent(y, "on") : OneBlockRewards.Event.AFTER_MINE;
        if (event != OneBlockRewards.Event.AFTER_MINE && event != OneBlockRewards.Event.ACT_START) {
            throw error(y, "on", "随机事件仅支持 after-mine 和 act-start");
        }
        if (event == OneBlockRewards.Event.ACT_START) {
            for (var g : grants) if (g.contains(OneBlockRewards.Output.PROGRESS)) throw error(y, "on", "禁止递归推进");
        }
        return event;
    }

    private static @Nullable ActionProgram parseActions(YamlSection y, OneBlockRewards.Event event) {
        if (!y.contains("actions")) return null;
        if (event != OneBlockRewards.Event.AFTER_MINE) throw error(y, "actions", "动作只能在 after-mine 遭遇期间执行");
        return OneBlockRewards.actions(y, "actions");
    }

    private static Pool pool(YamlSection y, OneBlockExpressions math) {
        keys(y, "on-claim", "cost", "chance", "grants");
        var chance = math.read(y, "chance", GAME);
        if (chance.inputs() == 0) chance.chance(new Frame(null));
        return new Pool(
                OneBlockRewards.prices(math, y, "cost"), chance,
                OneBlockRewards.rewards(math, y, "grants"),
                OneBlockRewards.rewards(math, y, "on-claim")
        );
    }

    private static double @Nullable [] bake(Expr<Frame> chance, int hard) {
        if (hard == 0 || (chance.inputs() & ~K) != 0) return null;
        double[] table = new double[hard + 1];
        Frame frame = new Frame(null);
        for (int i = 0; i < hard; i++) {
            frame.k = i;
            table[i] = chance.chance(frame);
        }
        table[hard] = 1;
        return table;
    }

    public boolean roll(OneBlockGame j, int step) {
        Frame f = j.frame;
        if (!when.test(f) || j.read(hits) >= cap.amount(f)) return false;
        boolean pity = hard > 0 && j.on(OneBlockServices.Kind.PITY) && pityActive.test(f);
        f.k = pity ? Math.clamp(j.read(counter) + step, 0, hard) : 0;
        double probability = pity ? probability(f) : base.chance(f);
        boolean hit = j.roll(salt + j.get(ACT)) < probability;
        if (pity) j.write(counter, hit ? 0 : f.k);
        if (!hit) return false;
        applyHit(j, f);
        return true;
    }

    private void applyHit(OneBlockGame j, Frame f) {
        if (debug) LOG.info("[OneBlock Debug] event={} hit player={} act={} pity={}", id, j.player, j.get(ACT), f.k);
        if (notice != null) j.notice = notice;
        if (fx.particle() != null || fx.sound() != null) j.noticeFx = fx;
        if (actions != null) j.programs.add(actions);
        j.change(hits, 1);
        f.level = 1;
        f.roll = j.roll(salt + j.get(ACT) + 71);
        OneBlockRewards.grant(f, grant);
        if (pool != null) j.change(pending, 1);
    }

    private double probability(Frame f) {
        if (f.k == hard) return 1;
        return table == null ? chance.chance(f) : table[f.k];
    }

    public boolean gamble(OneBlockGame j) {
        if (!active.test(j.frame)) return false;
        if (pool == null || j.read(pending) == 0) return false;
        j.frame.level = 1;
        if (!OneBlockRewards.pay(j.frame, pool.prices)) return false;
        j.change(pending, -1);
        j.add(GAMBLES, 1);
        if (j.roll(salt + j.get(GAMBLES)) < pool.win.chance(j.frame)) OneBlockRewards.grant(j.frame, pool.success);
        return true;
    }

    public boolean claim(OneBlockGame j) {
        if (pool == null || j.read(pending) == 0) return false;
        j.frame.level = Math.toIntExact(j.read(pending));
        OneBlockRewards.grant(j.frame, pool.normal);
        j.write(pending, 0);
        return true;
    }
}

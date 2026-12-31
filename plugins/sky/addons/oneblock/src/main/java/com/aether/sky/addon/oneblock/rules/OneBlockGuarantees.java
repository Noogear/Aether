package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.core.math.SeedMath;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockSymbols.Asset;

import java.util.ArrayList;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;

/** Guaranteed progression producer (events.kind = guarantee) bounded by tracks.cap. */
public final class OneBlockGuarantees {
    private record Source(
            int earned, int pass, Role world, Role fallback, Asset bound, Asset liquid,
            Expr<Frame> trade, Expr<Frame> chance, Expr<Frame> finish, Expr<Frame> bonus, Expr<Frame> when, int[] limits, int[] floors, long salt
    ) {
        private int rankIdx(int rank) { return Math.clamp(rank, 0, limits.length - 1); }

        public boolean advance(OneBlockGame j, Role role, boolean last, boolean crossed) {
            int ri = rankIdx(j.rank());
            if (limits[ri] == 0 || j.read(pass) >= limits[ri] || !when.test(j.frame)) return false;
            Role target = destination(j);
            if (role != target || !crossed && (!last || target != world)) return false;
            long n = j.roll(salt) < chance.chance(j.frame) ? 1 : 0;
            if (crossed) {
                j.frame.roll = j.roll(salt + 1);
                n += finish.amount(j.frame);
                n = Math.max(n, floors[ri] - j.read(earned));
            }
            n = Math.min(n, limits[ri] - j.read(pass));
            j.change(pass, n);
            split(j, n);
            return n > 0;
        }

        private Role destination(OneBlockGame j) {
            var track = j.rules.tracks;
            return track.active(world, j.frame) && track.quota(world, j.rank()) > 0 ? world : fallback;
        }

        public void split(OneBlockGame j, long n) {
            if (n == 0) return;
            if (n > 10000) throw new IllegalArgumentException("单次保底发放超过 10000");
            double fraction = trade.chance(j.frame);
            long traded = 0;
            for (int i = 0; i < n; i++) if (j.roll(salt + 2 + i) < fraction) traded++;
            bound.grant(j, n - traded);
            liquid.grant(j, traded);
            j.change(earned, n);
        }
    }

    private final Source[] sources;

    public OneBlockGuarantees(OneBlockContent source, OneBlockExpressions math, OneBlockPack rules) {
        var list = new ArrayList<Source>();
        source.all("events").forEach((id, y) -> {
            if (!text(y, "kind").equals("guarantee")) return;
            boolean enabled = math.symbols.enabled.contains("event." + id);
            var producer = compile(id, y, math, rules, enabled);
            if (enabled) list.add(producer);
        });
        sources = list.toArray(Source[]::new);
    }

    private static Source compile(String id, YamlSection y, OneBlockExpressions m, OneBlockPack rules, boolean enabled) {
        named(y, "world", "fallback-world", "split", "chance", "finish", "realm-bonus", "when", "lifetime-floor", "run-cap", "funds-gate");
        var splitSec = y.section("split");
        keys(splitSec, "bound", "liquid", "chance");
        var bound = m.symbols.personalCurrency(splitSec, text(splitSec, "bound"));
        var liquid = m.symbols.personalCurrency(splitSec, text(splitSec, "liquid"));
        if (bound.product() > 0 || bound.slot() < 0 || liquid.slot() < 0) {
            throw error(splitSec, "", "保底产出必须永久，绑定品禁止交易");
        }
        int size = (rules.tracks.enabled ? rules.tracks.cap : 0) + 1;
        var limits = new int[size];
        var floors = new int[size];
        var chance = m.optional(y, "chance", "0", R);
        var trade = m.optional(splitSec, "chance", "0", R);
        validate(y, m, limits, floors, chance, trade);
        if (rules.tracks.enabled && enabled && flag(y, "funds-gate", false) && rules.on(OneBlockServices.Kind.GATE)) {
            var accepted = java.util.List.of(rules.portal.currencies);
            if (!accepted.contains(bound) || !accepted.contains(liquid) || floors[rules.tracks.cap] < rules.portal.required) {
                throw error(y, "lifetime-floor", "累计保底无法支付门框");
            }
        }
        return new Source(
                m.symbols.slot("event." + id + ".earned"), m.symbols.slot("event." + id + ".pass"),
                OneBlockTracks.parseRole(y, "world"), OneBlockTracks.parseRole(y, "fallback-world"),
                bound, liquid, trade, chance,
                m.optional(y, "finish", "0", GAME | ROLL), m.optional(y, "realm-bonus", "0", GAME | ROLL | REALM_PHASE),
                m.optional(y, "when", "1", OneBlockExpressions.GAME), limits, floors, SeedMath.mix(id.hashCode())
        );
    }

    private static void validate(YamlSection y, OneBlockExpressions m, int[] limits, int[] floors, Expr<Frame> chance, Expr<Frame> trade) {
        var minimum = m.read(y, "lifetime-floor", R);
        var maximum = m.read(y, "run-cap", R);
        var frame = new Frame(null);
        int previous = 0;
        for (int i = 0; i < limits.length; i++) {
            frame.rank = i;
            chance.chance(frame);
            trade.chance(frame);
            int max = limits[i] = Math.toIntExact(maximum.amount(frame));
            int floor = floors[i] = Math.toIntExact(minimum.amount(frame));
            if (max > 10000 || floor < previous || floor - previous > max) {
                throw error(y, "lifetime-floor", "保底与单轮上限冲突 R" + i);
            }
            previous = floor;
        }
    }

    public boolean produces(Asset asset) {
        for (var source : sources) if (asset == source.bound || asset == source.liquid) return asset.active();
        return false;
    }

    public boolean advance(OneBlockGame j, Role role, boolean last, boolean crossed) {
        boolean hit = false;
        for (var s : sources) hit |= s.advance(j, role, last, crossed);
        return hit;
    }

    public void clear(OneBlockGame j) {
        for (var s : sources) {
            if (!s.when.test(j.frame)) continue;
            j.frame.roll = j.roll(s.salt + 5);
            s.split(j, s.bonus.amount(j.frame));
        }
    }

    public int cap(OneBlockGame j, int index) { return sources[index].limits[sources[index].rankIdx(j.rank())]; }
}

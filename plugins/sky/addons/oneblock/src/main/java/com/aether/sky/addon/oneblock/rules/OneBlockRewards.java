package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ActionProgram;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.core.math.SeedMath;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockSymbols.Asset;
import com.aether.sky.addon.oneblock.runtime.OneBlockBreakSettler;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Unified cost, reward grant (including split), and event-trigger compiler/executor. */
public final class OneBlockRewards {
    /** Internal OneBlock enum {@code Event}. */
    public enum Event { BEFORE_MINE, AFTER_MINE, ACT_START, ACT_COMPLETE, PHASE_COMPLETE, GAUGE_START, REALM_CLEAR, DUNGEON_CLEAR, CLAIM, REBIRTH, VISIT }
    /** Internal OneBlock record {@code Price}. */
    public record Price(Asset asset, Expr<Frame> amount) {}
    /** Internal OneBlock enum {@code Output}. */
    public enum Output { ASSET, PROGRESS, STATE, EXTRA_PITY, SPLIT }

    /** Internal OneBlock record {@code Grant}. */
    public record Grant(
            Output type, @Nullable Asset asset, int slot, Expr<Frame> amount, Expr<Frame> when,
            boolean assign, boolean enabled, @Nullable Grant onTrue, @Nullable Grant onFalse, long salt
    ) {
        public boolean shared() {
            if (type == Output.SPLIT) return onTrue.shared() || onFalse.shared();
            return asset != null && asset.shared();
        }

        public boolean contains(Output kind) {
            if (type == kind) return true;
            return type == Output.SPLIT && (onTrue.contains(kind) || onFalse.contains(kind));
        }

        public int inputs() {
            int result = when.inputs() | amount.inputs();
            return type == Output.SPLIT ? result | onTrue.inputs() | onFalse.inputs() : result;
        }

        public @Nullable Grant select(Frame frame) {
            if (!enabled || !when.test(frame)) return null;
            if (type != Output.SPLIT) return this;
            boolean yes = frame.j.roll(salt + frame.j.get(ACT)) < amount.chance(frame);
            return (yes ? onTrue : onFalse).select(frame);
        }

        public void apply(Frame frame, long n) {
            switch (type) {
                case ASSET -> {
                    if (assign) asset.assign(frame.j, n);
                    else asset.grant(frame.j, n);
                }
                case PROGRESS -> frame.j.add(PROGRESS, n);
                case EXTRA_PITY -> frame.extraPity = Math.clamp(n + frame.extraPity, 0, 10000);
                case STATE -> frame.j.write(slot, Math.min(1000000, Math.max(n, frame.j.read(slot))));
                case SPLIT -> {}
            }
        }
    }

    /** Internal OneBlock record {@code Trigger}. */
    public record Trigger(int slot, Expr<Frame> condition, Expr<Frame> chance, Grant[] rewards, long salt, @Nullable ActionProgram actions, @Nullable String trace) {
        public void dispatch(Frame f) {
            f.level = slot == OneBlockEffects.FREE ? 1 : Math.toIntExact(f.j.effectLevel(slot));
            if (f.level > 0 && condition.test(f) && f.j.roll(salt + f.j.get(ACT)) < chance.chance(f)) {
                f.roll = f.j.roll(salt + f.j.get(ACT) + 31);
                if (trace != null) OneBlockBreakSettler.LOG.info("[OneBlock Debug] trigger={} player={}", trace, f.j.player);
                grant(f, rewards);
                if (actions != null) f.j.programs.add(actions);
            }
        }
    }

    private OneBlockRewards() {}

    public static Price[] prices(OneBlockExpressions math, YamlSection y, String key) {
        return prices(math, y, key, false, R | LEVEL);
    }

    public static Price[] prices(OneBlockExpressions math, YamlSection y, String key, boolean shared) {
        return prices(math, y, key, shared, R | LEVEL);
    }

    public static Price[] prices(OneBlockExpressions math, YamlSection y, String key, boolean shared, int allowed) {
        var prices = list(y, key);
        if (prices.isEmpty()) throw error(y, key, "应声明至少一个扣费项");
        var out = new ArrayList<Price>();
        var seen = new java.util.HashSet<String>();
        for (var row : prices) {
            keys(row, "asset", "amount");
            String id = text(row, "asset");
            if (!seen.add(id)) throw error(row, "asset", "同一费用多次声明 " + id);
            var cost = math.read(row, "amount", allowed);
            if (cost.inputs() == 0 && (allowed & BURST) == 0) cost.amount(new Frame(null));
            var asset = shared ? math.symbols.currency(row, id) : math.symbols.personalCurrency(row, id);
            out.add(new Price(asset, cost));
        }
        return out.toArray(Price[]::new);
    }

    public static boolean pay(Frame f, Price[] cost) {
        if (f.due.length < cost.length) f.due = new long[cost.length];
        for (int i = 0; i < cost.length; i++) {
            Price p = cost[i];
            long n = f.due[i] = p.amount.amount(f);
            if (n > 0 && (!p.asset.active() || p.asset.balance(f.j) < n)) return false;
        }
        for (int i = 0; i < cost.length; i++) {
            if (!cost[i].asset.pay(f.j, f.due[i])) throw new IllegalStateException("OneBlock inconsistent cost");
        }
        return true;
    }

    public static String quote(Frame f, Price[] cost) {
        var out = new StringJoiner(" · ");
        for (Price p : cost) out.add(p.asset.caption() + " × " + p.amount.amount(f));
        return out.toString();
    }

    public static List<YamlSection> list(YamlSection y, String key) {
        var entries = y.sectionList(key);
        Object raw = y.rawValue(key);
        if (raw != null && (!(raw instanceof List<?> items) || items.size() != entries.size() || entries.size() > 128)) {
            throw error(y, key, "需要对象列表，最多 128 项");
        }
        return entries;
    }

    public static Grant[] rewards(OneBlockExpressions math, YamlSection y, String key) {
        return rewards(math, y, key, HOLDER);
    }

    public static Grant[] rewards(OneBlockExpressions math, YamlSection y, String key, int allowed) {
        var list = list(y, key);
        math.maxGrants = Math.max(math.maxGrants, list.size());
        var out = new Grant[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = grant(math, list.get(i), allowed, i);
        return out;
    }

    private static Grant grant(OneBlockExpressions math, YamlSection y, int allowed, int saltSeed) {
        String kind = text(y, "kind");
        var when = math.optional(y, "when", "1", allowed);
        return switch (kind) {
            case "progress" -> {
                keys(y, "kind", "value", "when");
                yield new Grant(Output.PROGRESS, null, 0, amount(math, y, "value", allowed), when, false, true, null, null, 0);
            }
            case "extra-pity" -> {
                keys(y, "kind", "value", "when");
                yield new Grant(Output.EXTRA_PITY, null, 0, amount(math, y, "value", allowed), when, false, true, null, null, 0);
            }
            case "asset" -> compileAssetGrant(math, y, when, allowed);
            case "state" -> compileStateGrant(math, y, when, allowed);
            case "split" -> compileSplitGrant(math, y, when, allowed, saltSeed);
            default -> throw error(y, "kind", "grants.kind 仅支持 asset、state、progress、extra-pity、split");
        };
    }

    private static Grant compileAssetGrant(OneBlockExpressions math, YamlSection y, Expr<Frame> when, int allowed) {
        keys(y, "kind", "target", "op", "value", "when");
        String op = text(y, "op");
        boolean assign = switch (op) {
            case "add" -> false;
            case "set" -> true;
            default -> throw error(y, "op", "asset 奖励 op 仅支持 add 或 set");
        };
        String id = text(y, "target");
        Asset asset = (allowed & SHARED) != 0 ? math.symbols.asset(y, id) : personalAsset(math, y, id);
        if (assign && (asset.wallet() || asset.shared())) throw error(y, "op", "钱包与岛屿资产不支持 set");
        return new Grant(Output.ASSET, asset, asset.slot(), amount(math, y, "value", allowed),
                when, assign, asset.active(), null, null, 0);
    }

    private static Asset personalAsset(OneBlockExpressions math, YamlSection y, String id) {
        var asset = math.symbols.asset(y, id);
        if (asset.shared()) throw error(y, id, "岛屿资产只在事务配方中使用");
        return asset;
    }

    private static Grant compileStateGrant(OneBlockExpressions math, YamlSection y, Expr<Frame> when, int allowed) {
        keys(y, "kind", "target", "value", "when");
        String symbol = "state." + text(y, "target");
        return new Grant(Output.STATE, null, math.symbols.slot(symbol), amount(math, y, "value", allowed),
                when, false, math.symbols.enabled.contains(symbol), null, null, 0);
    }

    private static Grant compileSplitGrant(OneBlockExpressions math, YamlSection y, Expr<Frame> when, int allowed, int saltSeed) {
        keys(y, "kind", "chance", "pass", "fail", "when");
        Expr<Frame> chance = math.read(y, "chance", allowed);
        if (chance.inputs() == 0) chance.chance(new Frame(null));
        Grant yes = grant(math, y.section("pass"), allowed, saltSeed * 3 + 1);
        Grant no = grant(math, y.section("fail"), allowed, saltSeed * 3 + 2);
        long salt = SeedMath.mix(y.fullPath("chance").hashCode() + saltSeed);
        return new Grant(Output.SPLIT, null, 0, chance, when, false, true, yes, no, salt);
    }

    private static Expr<Frame> amount(OneBlockExpressions math, YamlSection y, String field, int allowed) {
        var expr = math.read(y, field, allowed);
        if (expr.inputs() == 0) expr.amount(new Frame(null));
        return expr;
    }

    public static void grant(Frame f, Grant[] grants) {
        stage(f, grants);
        publish(f, grants.length);
    }

    public static boolean stage(Frame f, Grant[] grants) {
        boolean output = false;
        for (int i = 0; i < grants.length; i++) {
            var selected = grants[i].select(f);
            f.selected[i] = selected;
            if (selected == null) continue;
            long amount = selected.amount.amount(f);
            f.staged[i] = amount;
            output |= amount > 0 || selected.assign && selected.asset.balance(f.j) != amount;
        }
        return output;
    }

    public static void publish(Frame f, int size) {
        for (int i = 0; i < size; i++) {
            var selected = f.selected[i];
            if (selected != null) selected.apply(f, f.staged[i]);
        }
    }

    public static @Nullable ActionProgram actions(YamlSection row, String key) {
        return row.contains(key) ? field(row, key, ActionParser.core().programCodec()) : null;
    }

    private static @Nullable ActionProgram triggerActions(YamlSection row, Event event) {
        if (!row.contains("actions")) return null;
        return switch (event) {
            case BEFORE_MINE, AFTER_MINE, PHASE_COMPLETE, GAUGE_START, REALM_CLEAR -> actions(row, "actions");
            default -> throw error(row, "actions", "动作只能在锚点挖掘期间执行");
        };
    }

    public static Event parseEvent(YamlSection row, String key) {
        String raw = text(row, key);
        for (Event e : Event.values()) {
            if (e.name().toLowerCase(Locale.ROOT).replace('_', '-').equals(raw)) return e;
        }
        throw error(row, key, "未知触发事件（须小写）: " + raw);
    }

    public static void triggers(OneBlockExpressions math, YamlSection y, int slot, long salt, List<List<Trigger>> bins) {
        int sequence = 0;
        for (var row : list(y, "triggers")) {
            keys(row, "on", "when", "chance", "grants", "actions");
            var event = parseEvent(row, "on");
            int scope = HOLDER | switch (event) {
                case AFTER_MINE -> MINE_POST | YIELD;
                case BEFORE_MINE -> YIELD;
                case CLAIM -> CLAIM_YIELD;
                case REBIRTH -> REBIRTH_YIELD;
                default -> 0;
            };
            var grants = rewards(math, row, "grants", scope | ROLL);
            var program = triggerActions(row, event);
            if (grants.length == 0 && program == null) throw error(row, "grants", "触发器缺少奖励或动作");
            if (event == Event.ACT_COMPLETE || event == Event.ACT_START || event == Event.REBIRTH) {
                for (var g : grants) if (g.contains(Output.PROGRESS)) throw error(row, "on", "禁止递归推进");
            }
            var chance = math.optional(row, "chance", "1", scope);
            if (chance.inputs() == 0) chance.chance(new Frame(null));
            bins.get(event.ordinal()).add(new Trigger(slot, math.optional(row, "when", "1", scope),
                    chance, grants, salt + sequence++, program, flag(y, "debug", false) ? row.fullPath("on") + "/" + event : null));
        }
    }
}

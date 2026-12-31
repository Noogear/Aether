package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionProgram;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.core.math.SeedMath;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockState;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockEffects.Effect;
import com.aether.sky.addon.oneblock.rules.OneBlockEffects.Holder;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Event;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Price;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Trigger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Unified mechanics registry for upgrades (level/recipe), states (passive/timed/gauge/modes), random events, and challenge holders. */
public final class OneBlockMechanics {
    /** Internal OneBlock record {@code Gauge}. */
    public record Gauge(
            int slot, int charge, int channel, Expr<Frame> when, Expr<Frame> threshold, Expr<Frame> duration,
            boolean lifetime, @Nullable ActionProgram actions, Expr<Frame> active
    ) {
        public boolean advance(OneBlockGame j) {
            if (!active.test(j.frame)) return false;
            if (j.read(slot) > 0) j.change(slot, -1);
            if (!when.test(j.frame)) return false;
            long interval = threshold.amount(j.frame);
            if (interval < 1) throw new IllegalArgumentException("Invalid gauge threshold");
            if (lifetime) {
                if (j.get(LIFETIME) % interval != 0) return false;
            } else {
                j.change(charge, 1);
                if (j.read(charge) < interval) return false;
                j.write(charge, 0);
            }
            var length = duration.amount(j.frame);
            long target = Math.clamp(Math.round(j.stats(j.frame.role).target(
                    OneBlockEffects.Channel.GAUGE_DURATION, channel, length)), 0, 1000000);
            j.write(slot, target);
            if (actions != null) j.programs.add(actions);
            return true;
        }
    }

    /** Internal OneBlock enum {@code Timer}. */
    public enum Timer { BLOCKS, ACT, RUN }

    /** Internal OneBlock record {@code Modifier}. */
    public record Modifier(int slot, Timer timer, Price[] cost, Expr<Frame> duration, Expr<Frame> when, Expr<Frame> cap, @Nullable ActionProgram actions, Expr<Frame> active) {
        public boolean buy(OneBlockGame j, int count) {
            if (count < 1 || count > 10000 || cost.length == 0) return false;
            j.frame.level = count;
            long length = duration.amount(j.frame);
            long limit = cap.amount(j.frame);
            if (length == 0 || length + j.read(slot) > limit || !when.test(j.frame)) return false;
            if (!OneBlockRewards.pay(j.frame, cost)) return false;
            j.change(slot, length);
            if (actions != null) j.programs.add(actions);
            return true;
        }
    }

    public final Map<String, OneBlockRecipe> recipes = new LinkedHashMap<>();
    public final Map<String, OneBlockUpgrade> upgrades = new LinkedHashMap<>();
    public final Map<String, OneBlockMode> modes = new LinkedHashMap<>();
    public final Map<String, Modifier> modifiers = new LinkedHashMap<>();
    public final Map<String, OneBlockEncounter> encounters = new LinkedHashMap<>();
    public final OneBlockWeights.Tags tags = new OneBlockWeights.Tags();
    public final Holder[] holders;
    private final boolean[] accountEffects;
    private final boolean[] runEffects;
    private final boolean[] accountLevelSensitive;
    private final boolean[] runLevelSensitive;
    private final Trigger[][] triggers;
    private final Gauge[] gauges;
    private final OneBlockMode[] billed;
    private final Modifier[] timed;
    private final OneBlockEncounter[] automatic;
    private final OneBlockEncounter[] pooled;
    private final OneBlockEncounter[] onAct;

    public OneBlockMechanics(OneBlockContent source, OneBlockExpressions math, OneBlockPack rules) {
        int rankCap = rules.tracks.enabled ? rules.tracks.cap : 0;
        var holderList = new ArrayList<Holder>();
        var meters = new ArrayList<Gauge>();
        var timerList = new ArrayList<Modifier>();
        var claims = new ArrayList<OneBlockEncounter>();
        var bins = initBins();
        var disabled = initBins();

        compileUpgrades(source, math, rules, rankCap, holderList, bins, disabled);
        compileStates(source, math, rules, rankCap, holderList, meters, timerList, bins, disabled);
        compileEvents(source, math, rules, claims);
        compileChallengeHolders(source, math, rules, holderList, bins, disabled);

        holders = holderList.toArray(Holder[]::new);
        accountEffects = new boolean[math.symbols.player.size()];
        runEffects = new boolean[math.symbols.run.size()];
        accountLevelSensitive = new boolean[math.symbols.player.size()];
        runLevelSensitive = new boolean[math.symbols.run.size()];
        indexHolders();
        triggers = bins.stream().map(list -> list.toArray(Trigger[]::new)).toArray(Trigger[][]::new);
        gauges = meters.toArray(Gauge[]::new);
        timed = timerList.toArray(Modifier[]::new);
        billed = modes.values().stream().filter(OneBlockMode::billed).toArray(OneBlockMode[]::new);
        automatic = encounters.values().stream().filter(e -> e.event() == Event.AFTER_MINE).toArray(OneBlockEncounter[]::new);
        onAct = encounters.values().stream().filter(e -> e.event() == Event.ACT_START).toArray(OneBlockEncounter[]::new);
        pooled = claims.toArray(OneBlockEncounter[]::new);
        OneBlockValidator.validateCosts(source, rules, this, disabled.get(Event.CLAIM.ordinal()));
    }

    private static List<List<Trigger>> initBins() {
        var bins = new ArrayList<List<Trigger>>(Event.values().length);
        for (Event ignored : Event.values()) bins.add(new ArrayList<>());
        return bins;
    }

    private void compileUpgrades(
            OneBlockContent source, OneBlockExpressions math, OneBlockPack rules, int rankCap,
            List<Holder> holderList, List<List<Trigger>> bins, List<List<Trigger>> disabled
    ) {
        for (var entry : source.all("upgrades").entrySet()) {
            String id = entry.getKey();
            YamlSection row = entry.getValue();
            boolean enabled = flag(row, "enabled", true);
            String key = "upgrade." + id;
            int slot = math.symbols.slot(key);
            if (text(row, "kind").equals("recipe")) {
                var recipe = OneBlockRecipe.compile(row, math, slot);
                if (enabled) recipes.put(id, recipe);
            } else {
                var upgrade = OneBlockUpgrade.compile(id, row, math, rankCap);
                if (enabled) upgrades.put(id, upgrade);
            }
            attachHolderAndTriggers(row, math, slot, null, key, enabled, holderList, bins, disabled);
        }
    }

    private void compileStates(
            OneBlockContent source, OneBlockExpressions math, OneBlockPack rules, int rankCap,
            List<Holder> holderList, List<Gauge> meters, List<Modifier> timerList,
            List<List<Trigger>> bins, List<List<Trigger>> disabled
    ) {
        for (var entry : source.all("states").entrySet()) {
            String id = entry.getKey();
            YamlSection row = entry.getValue();
            boolean enabled = flag(row, "enabled", true);
            String key = "state." + id;
            String kind = text(row, "kind");
            int holderSlot = compileStateKind(kind, id, row, math, rankCap, enabled, meters, timerList);
            attachHolderAndTriggers(row, math, holderSlot, null, key, enabled, holderList, bins, disabled);
        }
    }

    private int compileStateKind(
            String kind, String id, YamlSection row, OneBlockExpressions math, int rankCap,
            boolean enabled, List<Gauge> meters, List<Modifier> timerList
    ) {
        int slot = math.symbols.slot("state." + id);
        return switch (kind) {
            case "passive" -> {
                named(row, "modifiers", "triggers");
                yield OneBlockEffects.FREE;
            }
            case "timed" -> {
                var mod = compileTimed(row, math, slot);
                if (enabled) {
                    timerList.add(mod);
                    if (mod.cost.length > 0) modifiers.put(id, mod);
                }
                yield slot;
            }
            case "gauge" -> {
                var meter = compileGauge(row, math, slot, id, rankCap);
                if (enabled) meters.add(meter);
                yield slot;
            }
            case "per-block", "per-run" -> {
                var mode = OneBlockMode.compile(id, row, math, tags, rankCap);
                if (enabled) modes.put(id, mode);
                yield slot;
            }
            default -> throw error(row, "kind", "未知状态类型 " + kind);
        };
    }

    private void compileEvents(OneBlockContent source, OneBlockExpressions math, OneBlockPack rules, List<OneBlockEncounter> claims) {
        for (var entry : source.all("events").entrySet()) {
            YamlSection row = entry.getValue();
            if (!text(row, "kind").equals("random")) continue;
            String id = entry.getKey();
            boolean enabled = flag(row, "enabled", true);
            var event = OneBlockEncounter.compile(id, row, math);
            if (enabled) encounters.put(id, event);
            if (event.pool() != null) claims.add(event);
        }
    }

    private void compileChallengeHolders(
            OneBlockContent source, OneBlockExpressions math, OneBlockPack rules,
            List<Holder> holderList, List<List<Trigger>> bins, List<List<Trigger>> disabled
    ) {
        for (var entry : source.all("challenges").entrySet()) {
            String id = entry.getKey();
            YamlSection row = entry.getValue();
            boolean enabled = flag(row, "enabled", true);
            String key = "challenge." + id;
            int slot = math.symbols.slot(key);
            var card = rules.expeditions.byKey(key);
            Role scope = card != null && !card.dungeon() ? card.world() : null;
            attachHolderAndTriggers(row, math, slot, scope, key, enabled, holderList, bins, disabled);
        }
    }

    private void attachHolderAndTriggers(
            YamlSection row, OneBlockExpressions math, int slot, @Nullable Role role, String key,
            boolean enabled, List<Holder> holderList, List<List<Trigger>> bins, List<List<Trigger>> disabled
    ) {
        if (row.contains("modifiers")) {
            Effect[] compiled = OneBlockEffects.compileList(math, row, "modifiers", tags);
            if (enabled && compiled.length > 0) holderList.add(new Holder(slot, role, compiled));
        }
        OneBlockRewards.triggers(math, row, slot, SeedMath.mix(key.hashCode()), enabled ? bins : disabled);
    }

    private Modifier compileTimed(YamlSection y, OneBlockExpressions math, int slot) {
        named(y, "cost", "duration", "timer", "cap", "when", "modifiers", "triggers", "actions");
        var timer = parseTimer(y);
        Price[] prices = y.contains("cost") ? OneBlockRewards.prices(math, y, "cost") : new Price[0];
        var duration = math.optional(y, "duration", "1", R | LEVEL);
        var cap = math.optional(y, "cap", y.string("duration", "1"), R | LEVEL);
        return new Modifier(slot, timer, prices, duration, math.optional(y, "when", "1", HOLDER),
                cap, OneBlockRewards.actions(y, "actions"), math.optional(y, "active-when", "1", GAME));
    }

    private static Timer parseTimer(YamlSection y) {
        String raw = y.contains("timer") ? text(y, "timer") : "blocks";
        for (Timer t : Timer.values()) {
            if (t.name().toLowerCase(Locale.ROOT).equals(raw)) return t;
        }
        throw error(y, "timer", "timer 仅支持小写 blocks、act、run: " + raw);
    }

    private Gauge compileGauge(YamlSection y, OneBlockExpressions math, int slot, String id, int rankCap) {
        named(y, "when", "threshold", "duration", "lifetime", "modifiers", "triggers", "actions");
        var threshold = math.read(y, "threshold", R);
        int maxRank = (threshold.inputs() & R) == 0 ? 0 : rankCap;
        var f = new Frame(null);
        for (int r = 0; r <= maxRank; r++) {
            f.rank = r;
            if (threshold.amount(f) < 1) throw error(y, "threshold", "充能阈值必须为正");
        }
        return new Gauge(
                slot, math.symbols.slot("state." + id + ".charge"), tags.register("gauge." + id),
                math.optional(y, "when", "1", OneBlockExpressions.GAME), threshold, math.read(y, "duration", GAME),
                flag(y, "lifetime", false), OneBlockRewards.actions(y, "actions"),
                math.optional(y, "active-when", "1", GAME)
        );
    }

    public boolean affects(int slot, long oldValue, long newValue) {
        boolean active = slot < 0 ? runEffects[~slot] : accountEffects[slot];
        if (!active) return false;
        boolean sensitive = slot < 0 ? runLevelSensitive[~slot] : accountLevelSensitive[slot];
        return sensitive || (oldValue == 0) != (newValue == 0);
    }

    private void indexHolders() {
        markSlot(OneBlockState.code(RANK), true);
        markSlot(OneBlockState.code(JUICED), true);
        markSlot(OneBlockState.code(CATALYST), true);
        markSlot(OneBlockState.code(REALM), true);
        markSlot(OneBlockState.code(BOSS), true);
        for (var holder : holders) {
            boolean usesLevel = false;
            for (var effect : holder.effects()) {
                usesLevel |= ((effect.value().inputs() | (effect.when() == null ? 0 : effect.when().inputs())) & LEVEL) != 0;
                for (int s : effect.value().slots()) markSlot(s, true);
                if (effect.when() != null) for (int s : effect.when().slots()) markSlot(s, true);
            }
            if (holder.slot() != OneBlockEffects.FREE) markSlot(holder.slot(), usesLevel);
        }
    }

    private void markSlot(int slot, boolean levelSensitive) {
        if (slot < 0) {
            runEffects[~slot] = true;
            if (levelSensitive) runLevelSensitive[~slot] = true;
        } else if (slot < accountEffects.length) {
            accountEffects[slot] = true;
            if (levelSensitive) accountLevelSensitive[slot] = true;
        }
    }

    public Trigger[][] allTriggers() { return triggers; }
    public OneBlockMode[] billedModes() { return billed; }

    public boolean listens(Event event) { return triggers[event.ordinal()].length != 0; }
    public void fire(Event event, OneBlockGame j) { for (var t : triggers[event.ordinal()]) t.dispatch(j.frame); }

    public void charge(OneBlockGame j) {
        for (var mode : billed) mode.tick(j, mode.window().test(j.frame));
    }

    public void tick(OneBlockGame j) {
        for (var mod : timed) if (mod.timer == Timer.BLOCKS && j.read(mod.slot) > 0 && mod.active.test(j.frame)) j.change(mod.slot, -1);
        for (var gauge : gauges) if (gauge.advance(j)) fire(Event.GAUGE_START, j);
        for (var mode : billed) {
            if (j.read(mode.burstSlot()) != 0 && !mode.window().test(j.frame)) j.write(mode.burstSlot(), 0);
        }
    }

    public void nextAct(OneBlockGame j, boolean running) {
        for (var mod : timed) if (mod.timer == Timer.ACT) j.write(mod.slot, 0);
        if (running) startAct(j);
    }

    public void startAct(OneBlockGame j) {
        for (var event : onAct) event.roll(j, 1);
        fire(Event.ACT_START, j);
    }

    public boolean draw(OneBlockGame j, int step) {
        boolean hit = false;
        for (var encounter : automatic) hit |= encounter.roll(j, step);
        return hit;
    }

    public boolean claim(OneBlockGame j) {
        boolean claimed = false;
        for (var e : pooled) claimed |= e.claim(j);
        return claimed;
    }

    public boolean stop(OneBlockGame j) {
        boolean stopped = false;
        for (var mode : billed) {
            stopped |= j.read(mode.slot()) > 0 || j.read(mode.budget()) > 0;
            mode.stop(j);
        }
        return stopped;
    }
}

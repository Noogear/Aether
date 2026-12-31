package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.math.BoundFormula;
import com.aether.core.math.FormulaSet.Definition;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.core.math.FormulaSet.Variable;
import com.aether.core.math.FormulaSet;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockState;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Formula compiler with full dotted namespaces (math/cycle/world/gate/ctx/stat), general lookup, and slot tracking. */
public final class OneBlockExpressions {
    public static final int R = 1, GOAL = 2, K = 4, LEVEL = 8, LIVE = 16, RATE = 32, BURST = 64, GATE = 128;
    public static final int MINE_POST = 256, ROLL = 512, YIELD = 1024, CLAIM_YIELD = 2048, REBIRTH_YIELD = 4096, SHARED = 8192;
    public static final int REALM_PHASE = 16384, ALL = 32767;
    private static final Pattern PHASE = Pattern.compile("\\bphase_is\\(\\s*([a-z][a-z0-9_]*:[a-z][a-z0-9_]*)\\s*\\)");
    private final OneBlockConfig.PhaseCatalog phases;
    public static final int GAME = R | GOAL | LIVE | GATE;
    public static final int HOLDER = GAME | LEVEL;

    public final OneBlockSymbols symbols;
    public int maxGrants;

    /** Internal OneBlock class {@code Frame}. */
    public static final class Frame extends BoundFormula.Frame {
        public final OneBlockGame j;
        public int level;
        public int k;
        public int extraPity;
        public int gain;
        public long before;
        private static final long[] EMPTY = new long[0];
        private static final OneBlockRewards.Grant[] NONE = new OneBlockRewards.Grant[0];
        public long[] staged = EMPTY;
        public long[] due = EMPTY;
        public OneBlockRewards.Grant[] selected = NONE;
        public double roll;
        public double statYield = 1;
        public double statActYield = 1;
        public double statRebirthSouls = 1;
        public int rank;
        public long required;
        public double rate;
        public boolean burst;
        public Role role = Role.OVERWORLD;

        public Frame(OneBlockGame j) { this.j = j; }

        public void reserve(int grants) {
            if (staged.length != grants) {
                staged = new long[grants];
                selected = new OneBlockRewards.Grant[grants];
            } else java.util.Arrays.fill(selected, null);
        }
        public int rank() { return j == null ? rank : j.rank(); }
        public long required() { return j == null ? required : j.required(); }
    }

    private final FormulaSet<Frame> formulas;

    public OneBlockExpressions(OneBlockContent source, OneBlockSymbols symbols, OneBlockConfig.PhaseCatalog phases) {
        this.phases = phases;
        this.symbols = symbols;
        var constants = new Object2DoubleOpenHashMap<String>();
        var tables = new HashMap<String, double[]>();
        var definitions = new HashMap<String, Definition>();
        var number = YamlCodec.doubleRange(-1e12, 1e12);
        var table = YamlCodec.listOf(number).validate(values -> !values.isEmpty() && values.size() <= 10001, "查表长度越界");
        source.constants().forEach((id, node) -> {
            double value = number.decodeOrThrow(node);
            constants.put("math." + id, value);
        });
        source.tables().forEach((id, node) -> {
            String key = "math." + id;
            if (constants.containsKey(key)) throw error(node, "查表与常量重名");
            tables.put(key, table.decodeOrThrow(node).stream().mapToDouble(Double::doubleValue).toArray());
        });
        source.mounts.forEach((id, enabled) -> {
            String gate = source.activation.get(id);
            String key = "mount." + id;
            if (enabled && !"1".equals(gate)) definitions.put(key, new Definition(expandPhases(gate), key, GAME));
            else constants.put(key, enabled ? 1d : 0d);
        });
        source.formulas().forEach((name, node) -> {
            String key = "math." + name;
            if (constants.containsKey(key) || tables.containsKey(key)) throw error(node, "公式与常量或查表重名");
            String expr = expandPhases(YamlCodec.NON_BLANK_STRING.decodeOrThrow(node));
            definitions.put(key, new Definition(expr, node.span().format() + " " + node.path(), ALL));
        });
        formulas = new FormulaSet<>(constants, tables, definitions, this::resolve);
        source.activation.forEach((id, gate) -> {
            if (!source.mounts.get(id)) formulas.compile("mount." + id, expandPhases(gate), GAME);
        });
    }

    private String expandPhases(String expression) {
        return PHASE.matcher(expression).replaceAll(m -> "__phase_" + phases.index(m.group(1)));
    }

    public Expr<Frame> read(YamlSection y, String key, int allowed) { return compile(y, key, y.string(key, ""), allowed); }
    public Expr<Frame> optional(YamlSection y, String key, String fallback, int allowed) {
        return compile(y, key, y.string(key, fallback), allowed);
    }

    public Expr<Frame> compile(YamlSection y, String key, String expression, int allowed) {
        try {
            return formulas.compile(y.fullPath(key), expandPhases(expression), allowed);
        } catch (IllegalArgumentException cause) {
            throw error(y, key, cause.getMessage());
        }
    }

    private Variable<Frame> resolve(String id) {
        if (id.startsWith("__phase_")) {
            int expected = Integer.parseInt(id.substring(8));
            return new Variable<>(REALM_PHASE, f -> f.j.inRealm(f.role) && OneBlockRoutes.index(f.j, f.role, 0) == expected ? 1 : 0);
        }
        if (symbols.slots.containsKey(id)) {
            if (!symbols.active(id)) return new Variable<>(LIVE, f -> 0);
            int index = symbols.slots.getInt(id);
            return new Variable<>(LIVE, f -> f.j.read(index), index);
        }
        if (id.startsWith("asset.")) {
            var asset = symbols.assets.get(id.substring(6));
            if (asset != null && asset.shared()) return new Variable<>(SHARED, asset.active() ? f -> asset.balance(f.j) : f -> 0);
        }
        var entry = VARIABLES.get(id);
        if (entry == null) throw new IllegalArgumentException("未知变量 " + id);
        return entry;
    }

    private static final Map<String, Variable<Frame>> VARIABLES = Map.ofEntries(
            Map.entry("ctx.gain", new Variable<>(MINE_POST, f -> f.gain)),
            Map.entry("ctx.before", new Variable<>(MINE_POST, f -> f.before)),
            Map.entry("cycle.rank", new Variable<>(R, Frame::rank)),
            Map.entry("cycle.req_progress", new Variable<>(GOAL, Frame::required)),
            Map.entry("cycle.progress", new Variable<>(LIVE, f -> f.j.get(PROGRESS), OneBlockState.code(PROGRESS))),
            Map.entry("cycle.act", new Variable<>(LIVE, f -> f.j.get(ACT), OneBlockState.code(ACT))),
            Map.entry("cycle.acts", new Variable<>(LIVE, f -> f.j.acts())),
            Map.entry("cycle.due", new Variable<>(LIVE, f -> f.j.get(DUE), OneBlockState.code(DUE))),
            Map.entry("cycle.claimed", new Variable<>(LIVE, f -> f.j.get(CLAIMED), OneBlockState.code(CLAIMED))),
            Map.entry("cycle.clears", new Variable<>(LIVE, f -> f.j.get(CLEARS), OneBlockState.code(CLEARS))),
            Map.entry("cycle.lifetime_breaks", new Variable<>(LIVE, f -> f.j.get(LIFETIME), OneBlockState.code(LIFETIME))),
            Map.entry("world.overworld", new Variable<>(LIVE, f -> f.role == Role.OVERWORLD ? 1 : 0)),
            Map.entry("world.nether", new Variable<>(LIVE, f -> f.role == Role.NETHER ? 1 : 0)),
            Map.entry("world.end", new Variable<>(LIVE, f -> f.role == Role.END ? 1 : 0)),
            Map.entry("world.overworld.progress", new Variable<>(LIVE, f -> f.j.get(OW), OneBlockState.code(OW))),
            Map.entry("world.nether.progress", new Variable<>(LIVE, f -> f.j.get(NE), OneBlockState.code(NE))),
            Map.entry("world.end.progress", new Variable<>(LIVE, f -> f.j.get(END_PROGRESS), OneBlockState.code(END_PROGRESS))),
            Map.entry("world.overworld.quota", new Variable<>(LIVE, f -> f.j.overworld())),
            Map.entry("world.nether.quota", new Variable<>(LIVE, f -> f.j.rules.tracks.nether(f.j.rank()))),
            Map.entry("world.end.quota", new Variable<>(LIVE, f -> f.j.rules.tracks.quota(Role.END, f.j.rank()))),
            Map.entry("gate.open", new Variable<>(GATE, f -> f.j.gateOpen ? 1 : 0)),
            Map.entry("ctx.level", new Variable<>(LEVEL, f -> f.level)),
            Map.entry("ctx.pity", new Variable<>(K, f -> f.k)),
            Map.entry("ctx.rate", new Variable<>(RATE, f -> f.rate)),
            Map.entry("ctx.burst", new Variable<>(BURST, f -> f.burst ? 1 : 0)),
            Map.entry("ctx.boosted", new Variable<>(LIVE, f -> f.j.get(JUICED) > 0 || f.j.get(CATALYST) > 0 ? 1 : 0)),
            Map.entry("ctx.realm", new Variable<>(LIVE, f -> f.j.inRealm(f.role) ? 1 : 0)),
            Map.entry("ctx.dungeon", new Variable<>(LIVE, f -> f.j.get(BOSS) > 0 ? 1 : 0)),
            Map.entry("ctx.roll", new Variable<>(ROLL, f -> f.roll)),
            Map.entry("stat.yield", new Variable<>(YIELD, f -> f.statYield)),
            Map.entry("stat.act_yield", new Variable<>(CLAIM_YIELD, f -> f.statActYield)),
            Map.entry("stat.rebirth_souls", new Variable<>(REBIRTH_YIELD, f -> f.statRebirthSouls)));
}

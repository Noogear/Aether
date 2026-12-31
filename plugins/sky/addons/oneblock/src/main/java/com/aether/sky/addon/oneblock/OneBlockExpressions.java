package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.math.BoundFormula;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import com.aether.sky.addon.oneblock.OneBlockGame.Role;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.OneBlockGame.Stat.*;

/** Formula compiler with full dotted namespaces (math/cycle/world/gate/ctx/stat), general lookup, and slot tracking. */
final class OneBlockExpressions {
    private static final Pattern DOT = Pattern.compile("\\b([a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)+)\\b");
    private static final Pattern RANDOM = Pattern.compile("(?i)\\b(?:rand|random)\\s*\\(|[~{}]");
    private static final int[] NO_SLOTS = new int[0];

    static final int R = 1, GOAL = 2, K = 4, LEVEL = 8, LIVE = 16, RATE = 32, BURST = 64, GATE = 128;
    static final int MINE_POST = 256, ROLL = 512, YIELD = 1024, CLAIM_YIELD = 2048, REBIRTH_YIELD = 4096, SHARED = 8192;
    static final int REALM_PHASE = 16384, ALL = 32767;
    private static final Pattern PHASE = Pattern.compile("\\bphase_is\\(\\s*([a-z][a-z0-9_]*:[a-z][a-z0-9_]*)\\s*\\)");
    private final OneBlockConfig.PhaseCatalog phases;
    static final int GAME = R | GOAL | LIVE | GATE;
    static final int HOLDER = GAME | LEVEL;

    final OneBlockSymbols symbols;
    int maxGrants;

    static final class Frame implements java.util.function.IntToDoubleFunction {
        private BoundFormula.DoubleInput<Frame>[] readers;
        @Override public double applyAsDouble(int index) { return readers[index].read(this); }
        final OneBlockGame j;
        int level;
        int k;
        int extraPity;
        int gain;
        long before;
        private static final long[] EMPTY = new long[0];
        private static final OneBlockRewards.Grant[] NONE = new OneBlockRewards.Grant[0];
        long[] staged = EMPTY;
        long[] due = EMPTY;
        OneBlockRewards.Grant[] selected = NONE;
        double roll;
        double statYield = 1;
        double statActYield = 1;
        double statRebirthSouls = 1;
        int rank;
        long required;
        double rate;
        boolean burst;
        Role role = Role.OVERWORLD;

        Frame(OneBlockGame j) { this.j = j; }

        void reserve(int grants) {
            if (staged.length != grants) {
                staged = new long[grants];
                selected = new OneBlockRewards.Grant[grants];
            } else java.util.Arrays.fill(selected, null);
        }
        int rank() { return j == null ? rank : j.rank(); }
        long required() { return j == null ? required : j.required(); }
    }

    record Expr(CompiledFormula function, BoundFormula.DoubleInput<Frame>[] readers, int inputs, int[] slots, String path) {
        double eval(Frame f) {
            if (function.isConstant()) return function.constantValue();
            var previous = f.readers;
            double value;
            try {
                f.readers = readers;
                value = function.evaluateLazy(f);
            } finally {
                f.readers = previous;
            }
            if (!Double.isFinite(value)) throw new IllegalArgumentException(path + " 结果不是有限数");
            return value;
        }

        boolean test(Frame f) { return eval(f) != 0; }

        long amount(Frame f) {
            double v = eval(f);
            if (v < 0 || v > 9007199254740991L || v != Math.rint(v)) {
                throw new IllegalArgumentException(path + " 要求非负整数，请显式 round 或 floor");
            }
            return (long) v;
        }

        double chance(Frame f) {
            double v = eval(f);
            if (v < 0 || v > 1) throw new IllegalArgumentException(path + " 概率越界");
            return v;
        }
    }

    private record LookupRef(double[] data, Expr indexExpr) {}

    private final Object2DoubleOpenHashMap<String> constants = new Object2DoubleOpenHashMap<>();
    private final Map<String, double[]> tables = new HashMap<>();
    private final Map<String, String> formulas = new HashMap<>();
    private final Map<String, YamlNode> formulaNodes = new HashMap<>();
    private final Map<String, Expr> compiled = new HashMap<>();
    private final Set<String> resolving = new HashSet<>();

    OneBlockExpressions(OneBlockContent source, OneBlockSymbols symbols, OneBlockConfig.PhaseCatalog phases) {
        this.phases = phases;
        this.symbols = symbols;
        loadConstants(source);
        loadTables(source);
        source.mounts.forEach((id, enabled) -> {
            String gate = source.activation.get(id);
            if (enabled && !"1".equals(gate)) formulas.put("mount." + id, gate);
            else constants.put("mount." + id, enabled ? 1d : 0d);
        });
        loadFormulas(source);
        source.activation.forEach((id, gate) -> {
            if (!source.mounts.get(id)) compileRaw("mount." + id, gate, GAME, null);
        });
    }

    private void loadConstants(OneBlockContent source) {
        var codec = YamlCodec.doubleRange(-1e12, 1e12);
        source.constants().forEach((name, node) -> {
            double value = decode(node, codec);
            constants.put("math." + name, value);
        });
    }

    private void loadTables(OneBlockContent source) {
        var codec = YamlCodec.listOf(YamlCodec.doubleRange(-1e12, 1e12));
        source.tables().forEach((id, node) -> {
            String key = "math." + id;
            if (constants.containsKey(key)) throw error(node, "查表与常量重名");
            var values = decode(node, codec);
            if (values.isEmpty() || values.size() > 10001) throw error(node, "查表长度越界");
            tables.put(key, values.stream().mapToDouble(Double::doubleValue).toArray());
        });
    }

    private void loadFormulas(OneBlockContent source) {
        source.formulas().forEach((name, node) -> {
            String key = "math." + name;
            if (constants.containsKey(key) || tables.containsKey(key)) throw error(node, "公式与常量或查表重名");
            String expr = decode(node, YamlCodec.NON_BLANK_STRING);
            formulas.put(key, expr);
            formulaNodes.put(key, node);
        });
        for (String name : formulas.keySet()) named(name);
    }

    private Expr named(String name) {
        Expr old = compiled.get(name);
        if (old != null) return old;
        if (resolving.size() >= 16 || !resolving.add(name)) throw new IllegalArgumentException("公式循环或超过 16 层 " + name);
        var node = formulaNodes.get(name);
        String path = node == null ? name : node.path();
        var result = compileRaw(path, formulas.get(name), node == null ? GAME : ALL, node);
        resolving.remove(name);
        compiled.put(name, result);
        return result;
    }

    Expr read(YamlSection y, String key, int allowed) { return compile(y, key, y.string(key, ""), allowed); }
    Expr optional(YamlSection y, String key, String fallback, int allowed) {
        return compile(y, key, y.string(key, fallback), allowed);
    }

    Expr compile(YamlSection y, String key, String expression, int allowed) {
        try {
            return compileRaw(y.fullPath(key), expression, allowed, null);
        } catch (IllegalArgumentException cause) {
            throw error(y, key, cause.getMessage());
        }
    }

    private Expr compileRaw(String path, String expression, int allowed, YamlNode errNode) {
        try {
            if (expression.isBlank() || expression.length() > 2048 || RANDOM.matcher(expression).find()) {
                throw new IllegalArgumentException("空白、过长或含非确定性语法");
            }
            var lookups = new ArrayList<LookupRef>();
            String rewritten = rewriteLookups(expression, path, allowed, lookups);
            rewritten = PHASE.matcher(rewritten).replaceAll(m -> "{__phase_" + phases.index(m.group(1)) + "}");
            String normalized = DOT.matcher(rewritten).replaceAll("{$1}");
            var formula = FormulaEngine.bindConstants(normalized, constants, false);
            return bindFormula(path, formula, lookups, allowed);
        } catch (IllegalArgumentException cause) {
            if (errNode != null) throw error(errNode, cause.getMessage());
            throw cause;
        }
    }

    private String rewriteLookups(String src, String path, int allowed, List<LookupRef> out) {
        var sb = new StringBuilder(src.length());
        int pos = 0;
        while (pos < src.length()) {
            int hit = findLookupCall(src, pos);
            if (hit < 0) {
                sb.append(src, pos, src.length());
                break;
            }
            sb.append(src, pos, hit);
            int open = src.indexOf('(', hit);
            int close = matchParen(src, open);
            String body = src.substring(open + 1, close);
            int comma = topLevelComma(body);
            if (comma < 0) throw new IllegalArgumentException("lookup 需要两个参数");
            String tableName = body.substring(0, comma).strip();
            double[] data = tables.get(tableName);
            if (data == null) throw new IllegalArgumentException("未知查表 " + tableName);
            Expr idx = compileRaw(path + "#lookup", body.substring(comma + 1).strip(), allowed, null);
            int id = out.size();
            out.add(new LookupRef(data, idx));
            sb.append("{__lut_").append(id).append('}');
            pos = close + 1;
        }
        return sb.toString();
    }

    private static int findLookupCall(String src, int from) {
        int i = src.indexOf("lookup", from);
        while (i >= 0) {
            boolean leftOk = i == 0 || !isIdentChar(src.charAt(i - 1));
            int after = i + 6;
            while (after < src.length() && Character.isWhitespace(src.charAt(after))) after++;
            if (leftOk && after < src.length() && src.charAt(after) == '(') return i;
            i = src.indexOf("lookup", i + 6);
        }
        return -1;
    }

    private static boolean isIdentChar(char c) { return Character.isLetterOrDigit(c) || c == '_' || c == '.'; }

    private static int matchParen(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        throw new IllegalArgumentException("lookup 缺少右括号");
    }

    private static int topLevelComma(String body) {
        int depth = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) return i;
        }
        return -1;
    }

    private Expr bindFormula(String path, CompiledFormula formula, List<LookupRef> lookups, int allowed) {
        var vars = formula.variableNames();
        @SuppressWarnings("unchecked")
        var inputs = (BoundFormula.DoubleInput<Frame>[]) new BoundFormula.DoubleInput<?>[vars.size()];
        var slotDeps = new IntLinkedOpenHashSet();
        int mask = 0;
        for (int n = 0; n < inputs.length; n++) {
            String name = vars.get(n);
            mask |= collectMaskAndSlots(name, lookups, slotDeps);
            inputs[n] = resolve(name, lookups);
        }
        if ((mask & ~allowed) != 0) throw new IllegalArgumentException("当前作用域不可引用 " + vars);
        int[] deps = slotDeps.isEmpty() ? NO_SLOTS : slotDeps.toIntArray();
        var result = new Expr(formula, inputs, mask, deps, path);
        if (mask == 0 && !Double.isFinite(result.eval(new Frame(null)))) throw new IllegalArgumentException("常量非有限数");
        return result;
    }

    private int collectMaskAndSlots(String id, List<LookupRef> lookups, IntLinkedOpenHashSet slotDeps) {
        if (id.startsWith("__lut_")) {
            var idx = lookups.get(Integer.parseInt(id.substring(6))).indexExpr;
            for (int s : idx.slots) slotDeps.add(s);
            return idx.inputs;
        }
        if (formulas.containsKey(id)) {
            var sub = named(id);
            for (int s : sub.slots) slotDeps.add(s);
            return sub.inputs;
        }
        if (symbols.slots.containsKey(id)) {
            if (symbols.active(id)) slotDeps.add(symbols.slots.getInt(id));
            return LIVE;
        }
        if (id.startsWith("__phase_")) return REALM_PHASE;
        if (shared(id) != null) return SHARED;
        var dependency = DEPENDENCIES.get(id);
        if (dependency != null) slotDeps.add(OneBlockState.code(dependency));
        var entry = VARIABLES.get(id);
        if (entry == null) throw new IllegalArgumentException("未知变量 " + id);
        return entry.mask;
    }

    private BoundFormula.DoubleInput<Frame> resolve(String id, List<LookupRef> lookups) {
        if (id.startsWith("__lut_")) {
            var ref = lookups.get(Integer.parseInt(id.substring(6)));
            return f -> ref.data[Math.clamp((int) ref.indexExpr.eval(f), 0, ref.data.length - 1)];
        }
        if (id.startsWith("__phase_")) {
            int expected = Integer.parseInt(id.substring(8));
            return f -> f.j.inRealm(f.role) && OneBlockRoutes.index(f.j, f.role, 0) == expected ? 1 : 0;
        }
        if (formulas.containsKey(id)) return named(id)::eval;
        if (symbols.slots.containsKey(id)) {
            if (!symbols.active(id)) return f -> 0;
            int index = symbols.slots.getInt(id);
            return f -> f.j.read(index);
        }
        var shared = shared(id);
        if (shared != null) return shared.active() ? f -> shared.balance(f.j) : f -> 0;
        return VARIABLES.get(id).read;
    }

    private OneBlockSymbols.Asset shared(String id) {
        if (!id.startsWith("asset.")) return null;
        var asset = symbols.assets.get(id.substring(6));
        return asset != null && asset.shared() ? asset : null;
    }

    private static final Map<String, OneBlockGame.Stat> DEPENDENCIES = Map.ofEntries(
            Map.entry("cycle.progress", PROGRESS), Map.entry("cycle.act", ACT), Map.entry("cycle.due", DUE),
            Map.entry("cycle.claimed", CLAIMED), Map.entry("cycle.clears", CLEARS), Map.entry("cycle.lifetime_breaks", LIFETIME),
            Map.entry("world.overworld.progress", OW), Map.entry("world.nether.progress", NE),
            Map.entry("world.end.progress", END_PROGRESS));

    private record Variable(int mask, BoundFormula.DoubleInput<Frame> read) {}
    private static final Map<String, Variable> VARIABLES = Map.ofEntries(
            Map.entry("ctx.gain", new Variable(MINE_POST, f -> f.gain)),
            Map.entry("ctx.before", new Variable(MINE_POST, f -> f.before)),
            Map.entry("cycle.rank", new Variable(R, Frame::rank)),
            Map.entry("cycle.req_progress", new Variable(GOAL, Frame::required)),
            Map.entry("cycle.progress", new Variable(LIVE, f -> f.j.get(PROGRESS))),
            Map.entry("cycle.act", new Variable(LIVE, f -> f.j.get(ACT))),
            Map.entry("cycle.acts", new Variable(LIVE, f -> f.j.acts())),
            Map.entry("cycle.due", new Variable(LIVE, f -> f.j.get(DUE))),
            Map.entry("cycle.claimed", new Variable(LIVE, f -> f.j.get(CLAIMED))),
            Map.entry("cycle.clears", new Variable(LIVE, f -> f.j.get(CLEARS))),
            Map.entry("cycle.lifetime_breaks", new Variable(LIVE, f -> f.j.get(LIFETIME))),
            Map.entry("world.overworld", new Variable(LIVE, f -> f.role == Role.OVERWORLD ? 1 : 0)),
            Map.entry("world.nether", new Variable(LIVE, f -> f.role == Role.NETHER ? 1 : 0)),
            Map.entry("world.end", new Variable(LIVE, f -> f.role == Role.END ? 1 : 0)),
            Map.entry("world.overworld.progress", new Variable(LIVE, f -> f.j.get(OW))),
            Map.entry("world.nether.progress", new Variable(LIVE, f -> f.j.get(NE))),
            Map.entry("world.end.progress", new Variable(LIVE, f -> f.j.get(END_PROGRESS))),
            Map.entry("world.overworld.quota", new Variable(LIVE, f -> f.j.overworld())),
            Map.entry("world.nether.quota", new Variable(LIVE, f -> f.j.rules.tracks.nether(f.j.rank()))),
            Map.entry("world.end.quota", new Variable(LIVE, f -> f.j.rules.tracks.quota(Role.END, f.j.rank()))),
            Map.entry("gate.open", new Variable(GATE, f -> f.j.gateOpen ? 1 : 0)),
            Map.entry("ctx.level", new Variable(LEVEL, f -> f.level)),
            Map.entry("ctx.pity", new Variable(K, f -> f.k)),
            Map.entry("ctx.rate", new Variable(RATE, f -> f.rate)),
            Map.entry("ctx.burst", new Variable(BURST, f -> f.burst ? 1 : 0)),
            Map.entry("ctx.boosted", new Variable(LIVE, f -> f.j.get(JUICED) > 0 || f.j.get(CATALYST) > 0 ? 1 : 0)),
            Map.entry("ctx.realm", new Variable(LIVE, f -> f.j.inRealm(f.role) ? 1 : 0)),
            Map.entry("ctx.dungeon", new Variable(LIVE, f -> f.j.get(BOSS) > 0 ? 1 : 0)),
            Map.entry("ctx.roll", new Variable(ROLL, f -> f.roll)),
            Map.entry("stat.yield", new Variable(YIELD, f -> f.statYield)),
            Map.entry("stat.act_yield", new Variable(CLAIM_YIELD, f -> f.statActYield)),
            Map.entry("stat.rebirth_souls", new Variable(REBIRTH_YIELD, f -> f.statRebirthSouls)));
}

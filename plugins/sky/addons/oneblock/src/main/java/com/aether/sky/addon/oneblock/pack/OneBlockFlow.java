package com.aether.sky.addon.oneblock.pack;

import com.aether.sky.addon.oneblock.game.OneBlockEntries;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards;
import com.aether.core.config.YamlSection;
import com.aether.sky.addon.oneblock.pack.OneBlockLinks.Edge;
import com.aether.sky.addon.oneblock.pack.OneBlockLinks.Port;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.aether.sky.addon.oneblock.pack.OneBlockBindings.*;
import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;

/** Inlines a bounded DAG into formula readers and one atomic array of writes per root. */
final class OneBlockFlow {
    private static final Pattern LOCAL = Pattern.compile("\\b(?:arg|self|calc|event|request)\\.[a-z][a-z0-9_]*\\b");
    private final OneBlockLinks links;
    private final boolean paid;
    private final Set<String> written = new HashSet<>();
    private final List<Map<String, Object>> pending = new ArrayList<>();
    final List<Map<String, Object>> changes = new ArrayList<>();
    final Map<String, String> cost = new LinkedHashMap<>();
    private int steps;

    OneBlockFlow(OneBlockLinks links, boolean paid) {
        this.links = links;
        this.paid = paid;
    }

    private static void self(OneBlockComposition.Instance instance, Map<String, String> locals) {
        for (String key : instance.body().section("state").keys()) {
            locals.put("self." + key, "asset." + instance.name() + "__" + key);
        }
    }

    static void project(OneBlockContent source, OneBlockComposition.Instance instance) {
        var projections = OneBlockRewards.list(instance.body(), "modifiers");
        if (projections.isEmpty()) return;
        var locals = new LinkedHashMap<String, String>();
        self(instance, locals);
        var effects = new ArrayList<Map<String, Object>>();
        for (var row : projections) {
            keys(row, "channel", "op", "target", "value", "when");
            var effect = new LinkedHashMap<>(row.rawMap());
            effect.put("when", and(instance.gate(), condition(row, locals)));
            effect.put("value", expr(row, "value", locals));
            effects.add(effect);
        }
        source.add("states", instance.name() + "__projection", instance.body().withEntries(Map.of(
                "kind", "passive", "enabled", instance.enabled(), "modifiers", effects)));
    }

    static String phase(YamlSection row) {
        String phase = row.string("phase", "award");
        if (!phase.equals("consume") && !phase.equals("award")) throw error(row, "phase", "须为 consume 或 award");
        return phase;
    }

    void root(Edge edge, Map<String, String> event, boolean reserved) {
        String gate = visit(edge, event, "1", reserved && !edge.optional());
        for (var change : pending) {
            change.put("when", and(gate, change.get("when").toString()));
            changes.add(change);
        }
        pending.clear();
    }

    String entry(Edge edge, OneBlockEntries.Entry entry) {
        var request = Map.of("request." + entry.argument(), "ctx.level");
        String gate = visit(edge, request, "1", false);
        for (var item : pending) {
            if (cost.containsKey(item.get("target"))) throw error(edge.row(), "to", "交易的付款和收款资产不能相同");
        }
        changes.addAll(pending);
        if (changes.isEmpty()) throw error(edge.row(), "", "入口没有实际产出");
        return gate;
    }

    private String visit(Edge edge, Map<String, String> event, String path, boolean reserved) {
        if (++steps > 128) throw error(edge.row(), "", "一次事件最多展开 128 个输入");
        var input = links.inputs.get(edge.to());
        if (input == null) throw error(edge.row(), "to", "未知输入 " + edge.to());
        var instance = input.instance();
        var row = input.row();
        var locals = new LinkedHashMap<String, String>();
        String valid = fields(row.section("args"), edge.row().section("args"), event, locals, "arg.");
        self(instance, locals);
        var calculations = row.section("calc");
        for (String key : calculations.keys()) {
            locals.put("calc." + key, formula(calculations, expr(calculations, key, locals)));
        }
        // Paid challenges reserve mandatory receivers before charging.
        String gate = reserved ? "1" : links.available(edge);
        gate = and(gate, and(valid, condition(edge.row(), event)));
        gate = and(gate, condition(row, locals));
        int start = pending.size();
        prices(row, locals, edge);
        String phase = phase(row);
        for (var change : OneBlockRewards.list(row, "grants")) change(change, locals, path, phase);
        for (var emit : OneBlockRewards.list(row, "emit")) {
            gate = and(gate, emit(input, emit, locals, path, reserved));
        }
        if (!edge.optional()) return gate;
        for (int i = start; i < pending.size(); i++) {
            var write = pending.get(i);
            write.put("when", and(gate, write.get("when").toString()));
        }
        return "1";
    }

    private String emit(Port input, YamlSection emit, Map<String, String> locals, String path, boolean reserved) {
        keys(emit, "port", "when", "fields");
        mappings(emit, "fields");
        String port = input.instance().path() + "." + text(emit, "port");
        var output = links.outputs.get(port);
        var values = new LinkedHashMap<String, String>();
        String valid = fields(output.row().section("fields"), emit.section("fields"), locals, values, "event.");
        String test = condition(emit, locals);
        for (var next : links.edges.getOrDefault(port, List.of())) {
            if (phase(links.inputs.get(next.to()).row()).equals("consume")) {
                throw error(next.row(), "to", "消费必须直接连接宿主事件");
            }
            var downstream = visit(next, values, and(path, test), reserved && !next.optional());
            valid = and(valid, downstream);
        }
        return test.equals("1") ? valid : "!(" + test + ") || (" + valid + ")";
    }

    static void validateFields(YamlSection schema) {
        for (String key : schema.keys()) {
            OneBlockCatalog.identifier(schema, key);
            var spec = schema.section(key);
            keys(spec, "type", "min", "max");
            if (!text(spec, "type").equals("int")) throw error(spec, "type", "端口字段应为整数");
            minimum(spec);
            maximum(spec);
        }
    }

    private String fields(YamlSection schema, YamlSection args, Map<String, String> parent, Map<String, String> locals, String prefix) {
        if (!schema.keys().equals(args.keys())) throw error(args, "", "传参字段须匹配 " + schema.keys());
        String valid = "1";
        for (String key : schema.keys()) {
            var spec = schema.section(key);
            String term = formula(args, expr(args, key, parent));
            int min = minimum(spec);
            int max = maximum(spec);
            if (args.rawValue(key) instanceof Number) number(args, key, min, max);
            valid = and(valid, term + " >= " + min + " && " + term + " <= " + max + " && floor(" + term + ") == " + term);
            locals.put(prefix + key, term);
        }
        return valid;
    }

    private void prices(YamlSection row, Map<String, String> locals, Edge edge) {
        if (!row.contains("cost")) return;
        if (!paid || steps != 1 || edge.optional()) throw error(row, "cost", "只允许持久入口的根输入扣费");
        for (var price : OneBlockRewards.list(row, "cost")) {
            keys(price, "asset", "amount");
            String amount = expr(price, "amount", locals);
            if (cost.putIfAbsent(text(price, "asset"), amount) != null) throw error(price, "asset", "重复扣费资产");
        }
        if (cost.isEmpty()) throw error(row, "cost", "费用为空");
    }

    private void change(YamlSection row, Map<String, String> locals, String path, String phase) {
        keys(row, "kind", "target", "value", "when", "op");
        String target = text(row, "target");
        boolean assign = switch (text(row, "kind")) {
            case "state" -> true;
            case "asset" -> false;
            default -> throw error(row, "kind", "仅支持私有状态赋值和货币入账");
        };
        if (!text(row, "op").equals(assign ? "set" : "add")) throw error(row, "op", "组件仅支持 state/set、asset/add");
        if (assign) {
            String slot = locals.get("self." + target);
            if (slot == null || !written.add(phase + "." + slot)) throw error(row, "target", "未声明或多次覆盖同一状态 " + target);
            target = slot.substring("asset.".length());
        }
        var change = new LinkedHashMap<String, Object>();
        change.put("kind", "asset");
        change.put("target", target);
        change.put("op", assign ? "set" : "add");
        change.put("value", expr(row, "value", locals));
        change.put("when", and(path, condition(row, locals)));
        pending.add(change);
    }

    private String formula(YamlSection row, String expr) {
        String id = "signal__" + links.source.formulas().size();
        links.source.collectMath(row.withEntries(Map.of("formulas", Map.of(id, expr))));
        return "math." + id;
    }

    private static String condition(YamlSection row, Map<String, String> locals) {
        return row.contains("when") ? expr(row, "when", locals) : "1";
    }

    private static String expr(YamlSection row, String key, Map<String, String> locals) {
        return replace(row.string(key, ""), LOCAL, locals, row);
    }
}

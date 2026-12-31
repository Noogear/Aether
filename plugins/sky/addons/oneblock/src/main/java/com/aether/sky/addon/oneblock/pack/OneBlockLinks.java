package com.aether.sky.addon.oneblock.pack;

import com.aether.sky.addon.oneblock.game.OneBlockEntries;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards;
import com.aether.core.config.YamlSection;
import com.aether.sky.addon.oneblock.pack.OneBlockComposition.Instance;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.aether.sky.addon.oneblock.pack.OneBlockBindings.and;
import static com.aether.sky.addon.oneblock.pack.OneBlockCatalog.identifier;
import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;

/** Resolves endpoints once. The running game never parses a link or looks up a port. */
final class OneBlockLinks {
    record Edge(String from, String to, boolean optional, boolean enabled, YamlSection row) {}
    record Port(Instance instance, YamlSection row) {}

    final OneBlockContent source;
    final Map<String, Port> inputs = new TreeMap<>();
    final Map<String, Port> outputs = new TreeMap<>();
    final Map<String, List<Edge>> edges = new TreeMap<>();
    private final Map<String, String> availability = new TreeMap<>();
    private final Map<String, String> incoming = new TreeMap<>();
    private final Map<String, String> outgoing = new TreeMap<>();
    private final Map<String, Instance> hosts = new TreeMap<>();
    private final Map<String, YamlSection> games = new TreeMap<>();

    OneBlockLinks(OneBlockContent source) {
        this.source = source;
    }

    void feature(Instance i) {
        var y = i.body();
        keys(y, "id", "params", "state", "inputs", "outputs", "modifiers");
        mappings(y, "params", "state", "inputs", "outputs");
        var states = y.section("state");
        for (String id : states.keys()) {
            var row = states.section(id);
            keys(row, "type", "scope", "initial");
            if (row.contains("initial")) number(row, "initial", 0, 0);
            if (!text(row, "type").equals("int")) {
                throw error(states, id, "状态应为从零开始的非负整数");
            }
            OneBlockBindings.counter(source, i.name() + "__" + identifier(states, id), row, text(row, "scope"));
        }
        OneBlockFlow.project(source, i);
        register(i, "inputs", inputs);
        register(i, "outputs", outputs);
        if (y.section("inputs").isEmpty()) throw error(y, "inputs", "组件缺少输入");
    }

    private void register(Instance i, String group, Map<String, Port> target) {
        var rows = i.body().section(group);
        for (String id : rows.keys()) {
            var row = rows.section(id);
            if (group.equals("inputs")) {
                keys(row, "args", "phase", "when", "calc", "cost", "grants", "emit");
                mappings(row, "args", "calc");
                OneBlockFlow.phase(row);
                OneBlockFlow.validateFields(row.section("args"));
            } else {
                keys(row, "fields", "delivery");
                mappings(row, "fields");
                OneBlockFlow.validateFields(row.section("fields"));
            }
            target.put(i.path() + "." + identifier(rows, id), new Port(i, row));
        }
    }

    void host(Instance i) {
        hosts.put(i.path(), i);
    }

    void game(String id, YamlSection game) {
        games.put(id, game);
        var ports = game.section("ports");
        keys(ports, "inputs", "outputs");
        mappings(ports, "inputs", "outputs");
        expose(id, ports.section("inputs"), "to", incoming, inputs);
        expose(id, ports.section("outputs"), "from", outgoing, outputs);
    }

    private void expose(String id, YamlSection aliases, String key, Map<String, String> result, Map<String, Port> ports) {
        for (String name : aliases.keys()) {
            var row = aliases.section(name);
            keys(row, key);
            String full = id + "." + text(row, key);
            if (!ports.containsKey(full) && !(key.equals("from") && nativeOutput(full))) {
                throw error(row, key, "未声明的组件端口 " + full);
            }
            result.put(id + "." + identifier(aliases, name), full);
        }
    }

    private boolean nativeOutput(String from) {
        var host = hosts.get(from.substring(0, from.lastIndexOf('.')));
        return host != null && outputGroup(host, from) != null;
    }

    private static @org.jspecify.annotations.Nullable String outputGroup(Instance host, String from) {
        String key = host.type() + from.substring(from.lastIndexOf('.'));
        return OUTPUTS.get(key);
    }

    private static final Map<String, String> OUTPUTS = Map.of(
            "realm.cleared", "challenges", "dungeon.cleared", "challenges",
            "random.hit", "events", "recipe.completed", "upgrades");

    void finish(YamlSection preset) {
        games.forEach((id, game) -> connect(id, game.section("links")));
        connect("", preset.section("links"));
        outputs.forEach(this::validateOutput);
        for (String name : inputs.keySet()) readiness(name, new HashSet<>());
        for (Instance host : hosts.values()) {
            if (isChallenge(host)) protectChallenge(host);
        }
        games.forEach((id, game) -> entries(id, game.section("entries")));
        edges.forEach((from, routes) -> {
            if (!outputs.containsKey(from)) trigger(from, routes);
        });
    }

    private boolean absent(String path) {
        int dot = path.indexOf('.');
        return dot > 0 && !source.mounts.containsKey(path.substring(0, dot));
    }

    private void connect(String mount, YamlSection links) {
        for (String name : new java.util.TreeSet<>(links.keys())) {
            var row = links.section(name);
            keys(row, "from", "to", "when", "args", "delivery", "enabled");
            mappings(row, "args");
            String from = text(row, "from");
            String to = text(row, "to");
            if (mount.isEmpty()) {
                if (optional(row) && (absent(from) || absent(to))) continue;
                from = outgoing.get(from);
                to = incoming.get(to);
            } else {
                if (!from.startsWith("ob:")) from = mount + "." + from;
                to = mount + "." + to;
            }
            if (from == null || to == null || !inputs.containsKey(to)) throw error(row, "", "连线必须引用已声明的端口");
            var edge = new Edge(from, to, optional(row), flag(row, "enabled", true), row);
            edges.computeIfAbsent(from, ignored -> new ArrayList<>()).add(edge);
        }
    }

    private static boolean optional(YamlSection row) {
        return switch (row.string("delivery", "required")) {
            case "optional" -> true;
            case "required" -> false;
            default -> throw error(row, "delivery", "须为 required 或 optional");
        };
    }

    private void validateOutput(String path, Port port) {
        long required = edges.getOrDefault(path, List.of()).stream().filter(edge -> !edge.optional()).count();
        boolean optional = optional(port.row());
        if (required > 1 || required == 0 && !optional) {
            throw error(port.row(), "delivery", path + " 需要唯一必要接收者");
        }
    }

    private static boolean isChallenge(Instance host) {
        return host.type().equals("realm") || host.type().equals("dungeon");
    }

    private void protectChallenge(Instance host) {
        var routes = edges.getOrDefault(host.path() + ".cleared", List.of());
        if (routes.stream().allMatch(Edge::optional)) {
            if (OneBlockRewards.list(host.body(), "grants").isEmpty()) throw error(host.body(), "", "付费挑战必须有通关产出");
            return;
        }
        String when = and(host.gate(), required(routes, new HashSet<>()));
        source.gateChallenge(host.name(), when);
    }

    String available(Edge edge) {
        return edge.enabled() ? availability.get(edge.to()) : "0";
    }

    private String required(List<Edge> routes, Set<String> stack) {
        String gate = "1";
        for (var edge : routes) {
            String condition = readiness(edge.to(), stack);
            if (!edge.optional()) gate = and(gate, edge.enabled() ? condition : "0");
        }
        return gate;
    }

    private String assetGate(String name) {
        var asset = source.require("assets", name);
        return flag(asset, "enabled", true) ? asset.string("active-when", "1") : "0";
    }

    private String readiness(String name, Set<String> stack) {
        String ready = availability.get(name);
        if (ready != null) return ready;
        var port = inputs.get(name);
        if (!stack.add(name) || stack.size() > 16) throw error(port.row(), "", "连线循环或超过 16 层 " + name);
        var instance = port.instance();
        String gate = instance.enabled() ? instance.gate() : "0";
        for (var change : OneBlockRewards.list(port.row(), "grants")) {
            if (!"asset".equals(text(change, "kind"))) continue;
            gate = and(gate, assetGate(text(change, "target")));
        }
        for (var price : OneBlockRewards.list(port.row(), "cost")) {
            gate = and(gate, assetGate(text(price, "asset")));
        }
        for (var emit : OneBlockRewards.list(port.row(), "emit")) {
            String from = instance.path() + "." + text(emit, "port");
            if (!outputs.containsKey(from)) throw error(emit, "port", "未声明的输出 " + from);
            gate = and(gate, required(edges.getOrDefault(from, List.of()), stack));
            if (gate.length() > 2048) throw error(emit, "port", "依赖条件过长");
        }
        stack.remove(name);
        availability.put(name, gate);
        return gate;
    }

    private void trigger(String from, List<Edge> routes) {
        var fields = new LinkedHashMap<String, String>();
        if (from.equals("ob:after-mine")) {
            fields.put("event.units", "1");
            fields.put("event.gain", "ctx.gain");
            fields.put("event.before", "ctx.before");
            fields.put("event.after", "cycle.progress");
        }
        boolean nativeEvent = from.startsWith("ob:");
        var host = nativeEvent ? null : hosts.get(from.substring(0, from.lastIndexOf('.')));
        boolean reserved = host != null && isChallenge(host);
        var plan = new OneBlockFlow(this, false);
        for (String phase : List.of("consume", "award")) {
            for (var edge : routes) {
                if (OneBlockFlow.phase(inputs.get(edge.to()).row()).equals(phase)) plan.root(edge, fields, reserved);
            }
        }
        var row = routes.getFirst().row();
        if (!nativeEvent) {
            if (host == null) throw error(row, "from", "未知实例 " + from);
            String group = outputGroup(host, from);
            if (group == null) throw error(row, "from", "未知宿主输出 " + from);
            source.appendRewards(group, host.name(), plan.changes);
            return;
        }
        String id = "signal__0__" + from.substring(3).replace('-', '_');
        var trigger = Map.of("on", from.substring(3), "grants", plan.changes);
        source.add("states", id, row.withEntries(Map.of("kind", "passive", "triggers", List.of(trigger))));
    }

    private void entries(String mount, YamlSection entries) {
        for (String name : entries.keys()) {
            var row = entries.section(name);
            String to = mount + "." + text(row, "to");
            var host = hosts.get(to.substring(0, to.lastIndexOf('.')));
            String key = mount + "." + identifier(entries, name);
            boolean enabled = flag(row, "enabled", true);
            if (host != null) {
                var entry = OneBlockEntries.host(host, to, row);
                source.declare(key, entry, enabled && host.enabled());
                continue;
            }
            String id = mount + "__entry__" + name;
            var entry = OneBlockEntries.compile(id, row);
            var plan = new OneBlockFlow(this, true);
            String gate = plan.entry(new Edge(key, to, false, enabled, row), entry);
            var recipe = new LinkedHashMap<String, Object>();
            recipe.put("kind", "recipe");
            recipe.put("cap", entry.max());
            recipe.put("enabled", enabled && inputs.get(to).instance().enabled());
            recipe.put("when", and("ctx.level >= " + entry.min(), gate));
            if (!plan.cost.isEmpty()) recipe.put("cost", plan.cost.entrySet().stream().map(e -> Map.of("asset", e.getKey(), "amount", e.getValue())).toList());
            recipe.put("grants", plan.changes);
            source.add("upgrades", id, row.withEntries(recipe));
            source.declare(key, entry, Boolean.TRUE.equals(recipe.get("enabled")));
        }
    }
}

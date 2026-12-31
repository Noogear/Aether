package com.aether.sky.addon.oneblock.pack;

import com.aether.core.config.YamlSection;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.aether.sky.addon.oneblock.pack.OneBlockCatalog.identifier;
import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;

/** Resolves a template's lexical scope before expressions, transactions and subscriptions are compiled. */
final class OneBlockWiring {
    private static final Set<String> TARGETS = OneBlockDomain.SYMBOLS.stream()
            .map(d -> d.name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private static final Pattern REF = Pattern.compile("\\b(" + String.join("|", TARGETS)
            + "|input|bound|shared)\\.([a-z][a-z0-9_]*)\\b");
    private static final Set<String> ASSET_FIELDS = Set.of("asset", "bound", "liquid", "accepted");
    private record Endpoint(String type, String name, String owner) {}
    private final String mount;
    private final YamlSection def;
    private final Map<String, String> locals = new HashMap<>();
    private final Map<String, Endpoint> outputs = new HashMap<>(), inputs = new HashMap<>();
    private final Set<String> absent = new java.util.HashSet<>();
    private final OneBlockContent source;
    private final List<Map<String, Object>> grants = new ArrayList<>();
    private final Set<String> shared = new java.util.HashSet<>();

    OneBlockWiring(String mount, YamlSection def, OneBlockContent source) {
        this.mount = mount;
        this.def = def;
        this.source = source;
        var rows = def.section("instances");
        for (String id : rows.keys()) {
            var row = rows.section(id);
            String use = text(row, "use");
            var domain = use.startsWith("ob:") ? OneBlockDomain.ofKind(use.substring(3)) : null;
            if (domain != null) declare(domain.name, alias(row, id), name(row, id));
        }
    }

    private void expose() {
        var exposed = def.section("outputs");
        for (String key : exposed.keys()) {
            String target = text(exposed, key);
            int dot = target.indexOf('.');
            String type = dot < 0 ? "" : target.substring(0, dot);
            String slot = locals.get(target);
            if (!TARGETS.contains(type) || slot == null) throw error(exposed, key, "只能公开本地实例 " + target);
            outputs.put(identifier(exposed, key), new Endpoint(type, slot, mount));
        }
    }

    private String alias(YamlSection row, String id) {
        return identifier(row, row.contains("local") ? text(row, "local") : id);
    }

    String name(YamlSection row, String id) { return mount + "__" + alias(row, id); }

    private void declare(String type, String key, String value) {
        if (locals.putIfAbsent(type + "." + key, value) != null) throw error(def, key, "局部名称重复 " + type + "." + key);
    }

    private static boolean supported(String type) {
        return TARGETS.contains(type) || type.equals("active");
    }

    void wire(Map<String, OneBlockWiring> peers, YamlSection bindings) {
        var schema = def.section("inputs");
        for (String key : bindings.keys()) {
            if (!schema.contains(key)) throw error(bindings, key, "未声明的输入");
        }
        for (String key : schema.keys()) {
            identifier(schema, key);
            String type = text(schema, key);
            if (!supported(type)) throw error(schema, key, "未知输入类型 " + type);
            if (bindings.contains(key)) connect(peers, bindings, key, type);
            else if (def.section("standalone").contains(key)) {
                String symbol = text(def.section("standalone"), key);
                if (!symbol.startsWith(type + ".") || !locals.containsKey(symbol)) throw error(def, key, "单挂目标类型错误");
                inputs.put(key, new Endpoint(type, locals.get(symbol), mount));
            }
            if (!inputs.containsKey(key)) absent.add(key);
        }
    }

    private void connect(Map<String, OneBlockWiring> peers, YamlSection bindings, String key, String type) {
        String ref = text(bindings, key);
        boolean optional = ref.startsWith("?");
        String[] path = (optional ? ref.substring(1) : ref).split("\\.", -1);
        boolean active = type.equals("active");
        if (path.length != (active ? 1 : 2)) throw error(bindings, key, "挂载或端口地址不正确 " + ref);
        for (String part : path) identifier(bindings, part);
        var peer = peers.get(path[0]);
        if (peer == null && optional) return;
        if (peer == null) throw error(bindings, key, "缺少挂载 " + path[0]);
        var end = active ? new Endpoint(type, path[0], path[0]) : peer.outputs.get(path[1]);
        if (end == null || !type.equals(end.type)) throw error(bindings, key, "端口不存在或类型不符 " + ref);
        inputs.put(key, end);
    }

    void resources(OneBlockBindings bindings, YamlSection args) {
        var schema = def.section("resources");
        for (String key : args.keys()) {
            if (!schema.contains(key)) throw error(args, key, "未声明的资源");
        }
        for (String key : schema.keys()) {
            var row = schema.section(key);
            keys(row, "name", "scope", "per-claim", "kind", "wallet", "market");
            String kind = row.string("kind", "currency");
            if (!OneBlockDomain.ASSET.accepts(kind)) throw error(row, "kind", "需要 currency 或 counter");
            int supply = row.contains("per-claim") ? number(row, "per-claim", 1, 100000000) : 0;
            String name = mount + "__" + identifier(schema, key);
            if (args.contains(key)) {
                name = bindings.resource(row, args, key, kind);
                shared.add(key);
            } else {
                var fields = new LinkedHashMap<>(row.rawMap());
                fields.remove("per-claim");
                fields.put("kind", kind);
                source.add("assets", name, row.withEntries(fields));
                if (supply > 0) grants.add(Map.of("kind", "asset", "target", name, "op", "add",
                        "value", supply + " * cycle.due"));
            }
            declare("asset", key, name);
        }
        expose();
    }

    void supply() {
        if (!grants.isEmpty()) {
            var trigger = Map.of("on", "claim", "grants", grants, "when", source.activation.get(mount));
            source.add("states", mount + "__0_supply", def.withEntries(Map.of("kind", "passive",
                    "enabled", source.mounts.get(mount), "active-when", source.activation.get(mount),
                    "triggers", List.of(trigger))));
        }
    }

    boolean connected(String key) {
        var endpoint = input(key);
        return endpoint != null && source.mounts.get(endpoint.owner);
    }

    String enabled(String key) {
        var endpoint = input(key);
        return endpoint == null ? "0" : "mount." + endpoint.owner;
    }

    private @Nullable Endpoint input(String key) {
        var endpoint = inputs.get(key);
        if (endpoint == null && !absent.contains(key)) throw error(def, "inputs", "未声明输入 " + key);
        return endpoint;
    }

    private String resolveInput(String type, String id) {
        var target = input(id);
        if (target == null) return "0";
        if (type.equals("bound")) return source.mounts.get(target.owner) ? "1" : "0";
        if (target.type.equals("active")) return enabled(id);
        return "(" + enabled(id) + " ? " + target.type + "." + target.name + " : 0)";
    }

    private String substitute(java.util.regex.MatchResult m) {
        String type = m.group(1);
        String id = m.group(2);
        if (type.equals("shared")) {
            if (!def.section("resources").contains(id)) throw error(def, "resources", "未声明资源 " + id);
            return shared.contains(id) ? "1" : "0";
        }
        if (type.equals("input") || type.equals("bound")) return resolveInput(type, id);
        if (id.contains("__") || type.equals("event") && !locals.containsKey(m.group())) return m.group();
        return type + "." + local(type, id);
    }

    String expression(String formula) {
        return REF.matcher(formula).replaceAll(m -> Matcher.quoteReplacement(substitute(m)));
    }

    private String local(String type, String key) {
        if (key.contains("__")) return key;
        String id = locals.get(type + "." + key);
        if (id == null) throw error(def, "instances", "未声明局部引用 " + type + "." + key);
        return id;
    }

    private @Nullable String target(String kind, String key) {
        if (!key.startsWith("input.")) return local(kind, key);
        String port = key.substring(6);
        if (!kind.equals(text(def.section("inputs"), port))) throw error(def, port, "需要 " + kind + " 端口");
        var endpoint = input(port);
        return endpoint == null ? null : endpoint.name;
    }

    private static @Nullable String domain(String use, Map<?, ?> node) {
        if (node.containsKey("channel")) return "stat.tag_weight".equals(node.get("channel")) ? null : "state";
        if (node.containsKey("kind")) {
            String kind = String.valueOf(node.get("kind"));
            return kind.equals("asset") || kind.equals("state") ? kind : null;
        }
        return switch (use) {
            case "ob:boost" -> "challenge";
            case "ob:pity-curve" -> "event";
            default -> null;
        };
    }

    @Nullable YamlSection body(YamlSection row, String use) {
        var fields = rewrite(row.rawMap(), use);
        return fields == null ? null : row.withEntries(fields);
    }

    private @Nullable Map<String, Object> rewrite(Map<?, ?> row, String use) {
        var result = new LinkedHashMap<String, Object>();
        String gate = "1";
        String kind = domain(use, row);
        for (var item : row.entrySet()) {
            String key = item.getKey().toString();
            Object value = item.getValue();
            if (key.equals("target") && value instanceof String id && kind != null) {
                String resolved = target(kind, id);
                if (resolved == null) return null;
                if (id.startsWith("input.")) gate = enabled(id.substring(6));
                result.put(key, resolved);
            } else {
                Object translated = translate(key, value);
                if (translated == null) return null;
                result.put(key, translated);
            }
        }
        if (!gate.equals("1") && !use.startsWith("ob:")) {
            result.put("when", OneBlockBindings.and(gate, String.valueOf(result.getOrDefault("when", "1"))));
        }
        return result;
    }

    private @Nullable Object translate(String key, Object value) {
        if (value instanceof Map<?, ?> row) return rewrite(row, "");
        if (value instanceof List<?> list) {
            var out = new ArrayList<Object>(list.size());
            for (var item : list) {
                Object next = item instanceof Map<?, ?> row ? rewrite(row, "") : translate(key, item);
                if (next != null) out.add(next);
            }
            return out;
        }
        return value instanceof String s ? scalar(key, s) : value;
    }

    private String scalar(String key, String s) {
        if (ASSET_FIELDS.contains(key)) return local("asset", s);
        if (OneBlockDomain.ASSET.accepts(key)) return locals.getOrDefault("asset." + s, s);
        return expression(s);
    }
}

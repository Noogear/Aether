package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlSection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.aether.sky.addon.oneblock.OneBlockBindings.and;
import static com.aether.sky.addon.oneblock.OneBlockCatalog.identifier;
import static com.aether.sky.addon.oneblock.OneBlockContent.*;

/** Links game instances before the host compiles slots, formula readers, timers and event arrays. */
final class OneBlockComposition {
    record Instance(String path, String name, String type, YamlSection body, boolean enabled, String gate) {}
    private static final java.util.regex.Pattern MATH_REF = java.util.regex.Pattern.compile("\\bmath\\.([a-z][a-z0-9_]*)\\b");
    private static final Map<String, String> GROUP = groups();
    private final OneBlockCatalog catalog;
    private final OneBlockContent source;
    private final String namespace, preset;
    private String environment = "";
    private final OneBlockLinks links;
    private final Map<String, OneBlockWiring> scopes = new LinkedHashMap<>();
    private final List<Instance> attachments = new ArrayList<>();
    private final List<Runnable> bindings = new ArrayList<>();

    OneBlockComposition(OneBlockCatalog catalog, OneBlockContent source, String key) {
        this.catalog = catalog;
        this.source = source;
        preset = key;
        namespace = OneBlockCatalog.namespace(key);
        links = new OneBlockLinks(source);
    }

    private static Map<String, String> groups() {
        Map<String, String> groups = new LinkedHashMap<>();
        register(groups, "worlds", "cycle", "overworld", "nether", "end");
        register(groups, "assets", "counter", "currency");
        register(groups, "upgrades", "level", "recipe");
        register(groups, "states", "per-block", "per-run", "gauge", "timed", "passive");
        register(groups, "events", "reserve", "once", "random", "guarantee");
        register(groups, "challenges", "realm", "dungeon");
        register(groups, "buttons", "button");
        for (var kind : OneBlockServices.Kind.values()) groups.put(kind.name().toLowerCase(java.util.Locale.ROOT), "services");
        return Map.copyOf(groups);
    }

    private static void register(Map<String, String> groups, String group, String... kinds) {
        for (String kind : kinds) groups.put(kind, group);
    }

    static @org.jspecify.annotations.Nullable String domain(String use) {
        if (!use.startsWith("ob:")) return null;
        var group = GROUP.get(use.substring(3));
        return group == null ? null : OneBlockSymbols.singular(group);
    }

    void assemble(YamlSection root) {
        keys(root, "id", "mounts", "links", "math", "bindings", "environment", "storage");
        mappings(root, "mounts", "links", "math", "bindings");
        source.collectMath(root.section("math"));
        var mounts = root.section("mounts");
        var config = root.section("bindings");
        OneBlockBoards.validateBindings(config);
        if (mounts.keys().size() > 256) throw error(root, "mounts", "最多 256 个挂载点");
        var definitions = new LinkedHashMap<String, YamlSection>();
        for (String id : new TreeSet<>(mounts.keys())) {
            var row = mounts.section(id);
            keys(row, "use", "with", "enabled", "active-when", "debug", "optional", "assets", "inputs", "board", "standalone");
            mappings(row, "with", "assets", "inputs");
            String name = text(row, "use");
            identifier(mounts, id);
            if (id.equals("environment")) throw error(mounts, id, "environment 保留给基础环境");
            if (flag(row, "optional", false) && catalog.missing(namespace, "games", name, row)) {
                source.missing.add(id);
                continue;
            }
            var def = catalog.resolve(namespace, "games", name, row);
            source.mounts.put(id, flag(row, "enabled", true));
            definitions.put(id, OneBlockBoards.specialize(def, row, config.section(id)));
        }
        foundation(root, definitions);
        definitions.forEach((id, def) -> {
            var scope = new OneBlockWiring(id, def, source);
            var row = mounts.section(id);
            var assets = OneBlockBoards.mergeBinding(row, config.section(id), "assets");
            scope.resources(new OneBlockBindings(source, catalog, namespace), assets);
            scopes.put(id, scope);
        });
        definitions.forEach((id, def) -> mount(id, def, mounts.section(id), config.section(id)));
        for (var a : attachments) attach(a);
        bindings.forEach(Runnable::run);
        links.finish(root);
    }

    private void foundation(YamlSection root, Map<String, YamlSection> definitions) {
        String selected = root.string("environment", "");
        var names = new TreeSet<String>();
        boolean cycle = false;
        if (!selected.isEmpty()) catalog.resolve(namespace, "environments", selected, root);
        for (var entry : definitions.entrySet()) {
            var def = entry.getValue();
            flag(def, "exclusive", false);
            flag(def, "export", false);
            cycle |= hasCycle(def.section("instances"));
            if (!def.contains("environment")) continue;
            String name = text(def, "environment");
            String author = OneBlockCatalog.namespace(text(root.section("mounts." + entry.getKey()), "use"));
            catalog.resolve(author, "environments", name, def);
            names.add(name);
        }
        if (cycle || definitions.isEmpty()) return;
        if (selected.isEmpty() && names.size() > 1) throw error(root, "environment", "多个基础环境，请显式指定一个");
        if (selected.isEmpty() && names.isEmpty()) return;
        String ref = selected.isEmpty() ? names.first() : selected;
        definitions.put("environment", catalog.resolve(OneBlockCatalog.namespace(ref), "environments", ref, root));
        environment = ref;
        source.mounts.put("environment", true);
    }

    private static boolean hasCycle(YamlSection rows) {
        for (String key : rows.keys()) {
            if ("ob:cycle".equals(rows.section(key).rawValue("use"))) return true;
        }
        return false;
    }

    private void mount(String id, YamlSection def, YamlSection mount, YamlSection config) {
        keys(config, "inputs", "assets", "board");
        mappings(config, "inputs", "assets");
        String name = mount.string("use", environment);
        keys(def, "id", "params", "instances", "active-when", "links", "ports", "entries", "math",
                "inputs", "outputs", "resources", "export", "environment", "exclusive", "standalone");
        mappings(def, "params", "instances", "entries", "links", "ports", "math", "inputs", "outputs", "resources");
        var scope = scopes.get(id);
        scope.wire(scopes, OneBlockBoards.mergeBinding(mount, config, "inputs"));
        var binder = new OneBlockBindings(source, catalog, namespace);
        var game = binder.bind(def, mount.section("with"), "", OneBlockCatalog.namespace(name));
        game = localMath(game, id);
        String gate = and(scope.expression(mount.string("active-when", "1")), scope.expression(game.string("active-when", "1")));
        source.activation.put(id, gate);
        scope.supply();
        source.collectMath(game.section("math").bindScalars("ref", Map.of(), scope::expression));
        boolean debug = flag(mount, "debug", false);
        var instances = game.section("instances");
        if (instances.isEmpty()) throw error(def, "instances", "空玩法");
        for (String key : new TreeSet<>(instances.keys())) {
            instantiate(OneBlockCatalog.namespace(name), id, identifier(instances, key), instances.section(key), gate, debug);
        }
        var resolved = game;
        bindings.add(() -> links.game(id, resolved));
    }

    private void instantiate(String owner, String mount, String id, YamlSection row, String gate, boolean debug) {
        keys(row, "use", "with", "enabled", "active-when", "local", "requires", "debug");
        mappings(row, "with");
        String use = text(row, "use");
        boolean enabled = flag(row, "enabled", true) && source.mounts.get(mount);
        String when = and(gate, scopes.get(mount).expression(row.string("active-when", "1")));
        var scope = scopes.get(mount);
        if (row.contains("requires")) {
            String check = scope.enabled(text(row, "requires"));
            enabled &= scope.connected(text(row, "requires"));
            when = and(when, check);
        }
        String path = mount + "." + id;
        String name = scope.name(row, id);
        var args = scope.body(row.section("with"), use);
        if (args == null) return;
        if (use.startsWith("ob:")) {
            String type = use.substring(3);
            args = diagnostics(type, row, args, flag(row, "debug", debug));
            if (type.equals("button")) args = button(mount, args);
            nativeInstance(new Instance(path, name, type, args, enabled, when));
        } else {
            if (row.contains("debug")) throw error(row, "debug", "组件不支持独立调试");
            var instance = new Instance(path, name, use, args, enabled, when);
            bindings.add(() -> bind(owner, instance));
        }
    }

    private static YamlSection diagnostics(String type, YamlSection row, YamlSection args, boolean trace) {
        if (args.contains("debug")) throw error(args, "debug", "debug 属于实例");
        String group = GROUP.get(type);
        if (group == null || !Set.of("events", "challenges", "upgrades", "states").contains(group)) {
            if (row.contains("debug")) throw error(row, "debug", "此静态定义不支持调试");
            return args;
        }
        if (!trace) return args;
        var changes = new LinkedHashMap<>(args.rawMap());
        changes.put("debug", true);
        return args.withEntries(changes);
    }

    private static YamlSection button(String mount, YamlSection args) {
        if (!args.contains("entry")) return args;
        if (args.contains("action")) throw error(args, "action", "entry 与 action 互斥");
        var fields = new LinkedHashMap<>(args.rawMap());
        fields.remove("entry");
        fields.put("action", "use " + mount + " " + text(args, "entry"));
        return args.withEntries(fields);
    }

    private static YamlSection localMath(YamlSection game, String mount) {
        if (!game.contains("math")) return game;
        var math = game.section("math");
        keys(math, "constants", "tables", "formulas");
        mappings(math, "constants", "tables", "formulas");
        var local = new LinkedHashMap<String, Object>();
        var names = new java.util.HashSet<String>();
        for (String group : math.keys()) {
            var entries = new LinkedHashMap<String, Object>();
            var definitions = math.section(group);
            for (String key : definitions.keys()) {
                String id = identifier(definitions, key);
                names.add(id);
                entries.put(mount + "__" + id, definitions.rawValue(key));
            }
            local.put(group, entries);
        }
        return game.withValue("math", local).bindScalars("ref", Map.of(), s -> MATH_REF.matcher(s).replaceAll(
                m -> names.contains(m.group(1)) ? "math." + mount + "__" + m.group(1) : m.group()));
    }

    private void bind(String owner, Instance i) {
        var feature = catalog.resolve(owner, "features", i.type, i.body);
        var bound = new OneBlockBindings(source, catalog, owner).bind(feature, i.body, i.name, OneBlockCatalog.namespace(i.type));
        identities(i.name, preset + "/" + i.path + "/" + i.type + "/", feature);
        links.feature(new Instance(i.path, i.name, i.type, bound, i.enabled, i.gate));
    }

    private void identities(String name, String identity, YamlSection feature) {
        for (String field : feature.section("state").keys()) {
            source.identities.put("asset." + name + "__" + field, identity + field);
        }
        for (String param : feature.section("params").keys()) {
            source.identities.put("asset." + name + "__bound_" + param, identity + "param." + param);
        }
    }

    private void nativeInstance(Instance i) {
        if (Set.of("route", "boost", "pity-curve").contains(i.type)) {
            attachments.add(i);
            return;
        }
        String group = GROUP.get(i.type);
        if (group == null) throw error(i.body, "", "未知宿主能力 ob:" + i.type);
        var fields = new LinkedHashMap<>(i.body.rawMap());
        if (fields.containsKey("kind") || fields.containsKey("enabled") || fields.containsKey("active-when")) {
            throw error(i.body, "", "能力类型、开关和激活条件属于实例");
        }
        if (!group.equals("buttons")) fields.put("kind", i.type);
        fields.put("enabled", i.enabled);
        if (!i.gate.equals("1")) guard(i, group, fields);
        source.add(group, i.name, i.body.withEntries(fields));
        links.host(i);
    }

    private static void guard(Instance i, String group, Map<String, Object> fields) {
        fields.put("active-when", i.gate);
        if (!Set.of("services", "assets", "worlds").contains(group)
                && !Set.of("passive", "once", "reserve").contains(i.type)) {
            fields.put("when", and(i.gate, i.body.string("when", "1")));
        }
        for (String key : List.of("modifiers", "triggers")) {
            if (!i.body.contains(key)) continue;
            var result = new ArrayList<Map<String, Object>>();
            for (var row : OneBlockRewards.list(i.body, key)) {
                var nested = new LinkedHashMap<>(row.rawMap());
                nested.put("when", and(i.gate, row.string("when", "1")));
                result.add(nested);
            }
            fields.put(key, result);
        }
    }

    private static String target(Instance i, OneBlockContent source) {
        String target = text(i.body, "target");
        if (!i.type.equals("route")) return target;
        for (var row : source.all("worlds").entrySet()) {
            if (target.equals(row.getValue().rawValue("kind"))) return row.getKey();
        }
        throw error(i.body, "target", "未绑定世界 " + target);
    }

    private void attach(Instance i) {
        var body = i.body;
        String target = target(i, source);
        String group = switch (i.type) {
            case "route" -> "worlds";
            case "boost" -> "challenges";
            case "pity-curve" -> "events";
            default -> throw error(body, "", "无法装配 " + i.type);
        };
        var row = source.require(group, target);
        if (!i.enabled) source.disabledAttachments.add(i);
        var fields = attachment(i);
        if (i.type.equals("pity-curve") && !"random".equals(text(row, "kind"))) {
            throw error(body, "target", "保底曲线只能装配到随机事件");
        }
        if (i.type.equals("route") && "cycle".equals(text(row, "kind"))) throw error(body, "target", "需要世界轨道");
        if (i.enabled) fields.forEach((k, v) -> source.attach(group, target, k, v));
    }

    private static Map<String, Object> attachment(Instance i) {
        var body = i.body;
        var values = new LinkedHashMap<>(body.rawMap());
        values.remove("target");
        if (values.isEmpty()) throw error(body, "target", "挂件缺少配置");
        switch (i.type) {
            case "route" -> {
                keys(body, "target", "offers", "choice", "home", "compass", "fusion");
                mappings(body, "choice", "home", "compass", "fusion");
                values.replaceAll((k, v) -> k.equals("offers") ? v : gated(body.section(k), i.gate));
                return values;
            }
            case "boost" -> {
                keys(body, "target", "cost", "when");
                return Map.of("boost", gated(body.withEntries(values), i.gate));
            }
            default -> {
                keys(body, "target", "cap", "chance");
                if (!i.gate.equals("1")) values.put("active-when", i.gate);
                return Map.of("pity", values);
            }
        }
    }

    static void validateAttachments(OneBlockContent source, OneBlockPack rules, OneBlockExpressions math) {
        for (var i : source.disabledAttachments) {
            String target = target(i, source);
            var fields = attachment(i);
            if ("boost".equals(i.type)) {
                OneBlockExpeditions.compileBoost(i.body.withEntries(fields), math);
                continue;
            }
            boolean route = "route".equals(i.type);
            var row = source.require(route ? "worlds" : "events", target);
            var test = new LinkedHashMap<>(row.rawMap());
            test.putAll(fields);
            if (route) new OneBlockRoutes(rules, math, Map.of(OneBlockTracks.parseRole(row, "kind"), row.withEntries(test)));
            else OneBlockEncounter.compile(target, row.withEntries(test), math);
        }
    }

    private static Map<String, Object> gated(YamlSection body, String gate) {
        var result = new LinkedHashMap<>(body.rawMap());
        result.put("when", and(gate, body.string("when", "1")));
        return result;
    }
}

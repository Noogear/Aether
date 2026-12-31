package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlSection;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;

/** Partitions exclusive physical capabilities before linking. A player occupies one board at a time. */
final class OneBlockBoards {
    private OneBlockBoards() {}

    static Map<String, YamlSection> split(OneBlockCatalog catalog, String ns, YamlSection root) {
        var mounts = root.section("mounts");
        var partitions = new TreeMap<String, Map<String, Object>>();
        var missing = new TreeMap<String, Object>();
        if (mounts.keys().size() > 256) throw error(root, "mounts", "最多 256 个挂载点");
        for (String id : mounts.keys()) {
            var row = mounts.section(id);
            if (flag(row, "optional", false) && catalog.missing(ns, "games", text(row, "use"), row)) {
                missing.put(id, row.rawMap());
                continue;
            }
            String board = destination(catalog, ns, id, row, root.section("bindings." + id));
            partitions.computeIfAbsent(board, ignored -> new TreeMap<>()).put(id, row.rawMap());
        }
        if (partitions.isEmpty()) partitions.put("main", Map.of());
        if (partitions.size() > 64) throw error(root, "mounts", "独立运行空间超过 64 个");
        if (partitions.size() == 1) return Map.of(partitions.firstKey(), root);
        partitions.get(partitions.containsKey("main") ? "main" : partitions.firstKey()).putAll(missing);
        validateLinks(root);
        var result = new TreeMap<String, YamlSection>();
        partitions.forEach((name, members) -> result.put(name, partitionPlan(root, name, members)));
        return result;
    }

    private static YamlSection partitionPlan(YamlSection root, String name, Map<String, Object> members) {
        var plan = root.withValue("mounts", members);
        if (root.contains("links")) plan = plan.withValue("links", localLinks(root, members));
        if (root.contains("bindings") && !name.equals("main")) {
            var bindings = new TreeMap<>(root.section("bindings").rawMap());
            bindings.keySet().retainAll(members.keySet());
            plan = plan.withValue("bindings", bindings);
        }
        return plan;
    }

    private static String destination(OneBlockCatalog catalog, String ns, String id, YamlSection row, YamlSection config) {
        String ref = text(row, "use");
        if (row.contains("board") && config.contains("board")) {
            throw error(row, "board", "board 不能同时在 mounts 和 bindings 中重复指定");
        }
        if (row.contains("board")) return OneBlockCatalog.identifier(row, text(row, "board"));
        if (config.contains("board")) return OneBlockCatalog.identifier(config, text(config, "board"));
        return flag(catalog.resolve(ns, "games", ref, row), "exclusive", false) ? id : "main";
    }

    static void validateBindings(YamlSection bindings) {
        for (String id : bindings.keys()) {
            OneBlockCatalog.identifier(bindings, id);
            mappings(bindings, id);
            var row = bindings.section(id);
            keys(row, "inputs", "assets", "board");
            mappings(row, "inputs", "assets");
            if (row.contains("board")) OneBlockCatalog.identifier(row, text(row, "board"));
        }
    }

    static YamlSection mergeBinding(YamlSection mount, YamlSection config, String key) {
        if (mount.contains(key) && config.contains(key)) {
            throw error(mount, key, key + " 不能同时在 mounts 和 bindings 中重复指定");
        }
        return (mount.contains(key) ? mount : config).section(key);
    }

    static YamlSection specialize(YamlSection def, YamlSection mount, YamlSection config) {
        mappings(def, "standalone");
        var extra = def.section("standalone");
        boolean use = flag(mount, "standalone", config.isEmpty() && !mount.contains("inputs"));
        if (extra.isEmpty()) return def;
        keys(extra, "instances", "entries", "targets");
        mappings(extra, "instances", "entries", "targets");
        var fields = new TreeMap<>(def.rawMap());
        fields.remove("standalone");
        if (use) {
            for (String key : List.of("instances", "entries")) {
                var local = new TreeMap<>(def.section(key).rawMap());
                extra.section(key).rawMap().forEach((name, item) -> {
                    if (local.putIfAbsent(name, item) != null) throw error(extra, name, "重复的独立模式字段");
                });
                fields.put(key, local);
            }
            fields.put("standalone", extra.section("targets").rawMap());
        } else {
            validateInactiveStandalone(def, extra);
        }
        return def.withEntries(fields);
    }

    private static void validateInactiveStandalone(YamlSection def, YamlSection extra) {
        var instances = extra.section("instances");
        for (String id : instances.keys()) {
            OneBlockCatalog.identifier(instances, id);
            mappings(instances, id);
            if (def.section("instances").contains(id)) throw error(instances, id, "重复的独立模式字段");
            var row = instances.section(id);
            keys(row, "use", "with", "enabled", "active-when", "local", "requires", "debug");
            mappings(row, "with");
            text(row, "use");
        }
        var entries = extra.section("entries");
        for (String id : entries.keys()) {
            OneBlockCatalog.identifier(entries, id);
            mappings(entries, id);
            if (def.section("entries").contains(id)) throw error(entries, id, "重复的独立模式字段");
            var row = entries.section(id);
            text(row, "to");
            text(row, "access");
        }
        var targets = extra.section("targets");
        for (String key : targets.keys()) {
            OneBlockCatalog.identifier(targets, key);
            text(targets, key);
        }
    }

    private static void validateLinks(YamlSection root) {
        var links = root.section("links");
        for (String key : links.keys()) {
            var row = links.section(key);
            if ("optional".equals(row.rawValue("delivery"))) continue;
            for (String side : List.of("from", "to")) {
                if (!root.section("mounts").contains(owner(row, side))) throw error(row, side, "必要连接找不到挂载");
            }
        }
    }

    private static Map<String, Object> localLinks(YamlSection root, Map<String, Object> members) {
        var result = new TreeMap<String, Object>();
        var links = root.section("links");
        for (String key : links.keys()) {
            var row = links.section(key);
            boolean from = members.containsKey(owner(row, "from"));
            boolean to = members.containsKey(owner(row, "to"));
            if (from != to && !"optional".equals(row.rawValue("delivery"))) {
                throw error(row, "to", "必要连接的两端必须在相同运行空间");
            }
            if (from && to) result.put(key, row.rawMap());
        }
        return result;
    }

    private static String owner(YamlSection row, String key) {
        String ref = text(row, key);
        int dot = ref.indexOf('.');
        if (dot < 1) throw error(row, key, "需要挂载名.端口名");
        return ref.substring(0, dot);
    }
}

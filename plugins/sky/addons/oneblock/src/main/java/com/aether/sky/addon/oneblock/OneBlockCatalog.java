package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlSection;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.sky.addon.oneblock.OneBlockPhasePack.PhaseSource;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockSpreadConfig.SpreadConfig;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;

/** Unordered source documents. References become visible only after dependency and export checks. */
final class OneBlockCatalog {
    static final List<String> GROUPS = List.of("features", "games", "presets", "environments");
    private static final java.util.regex.Pattern INTERNAL = java.util.regex.Pattern.compile("__|\\bmount\\.[a-z]");
    private record Document(String namespace, String group, YamlSection body) {
        Map<String, Object> snapshot() {
            return Map.of("namespace", namespace, "group", group, "body", body.rawMap());
        }
    }
    private record Environment(PhaseCatalog phases, SpreadConfig spread, byte[] contract) {}
    private final List<Document> documents = new java.util.ArrayList<>();
    private final Map<String, YamlSection> packs = new TreeMap<>();
    private final Map<String, YamlSection> definitions = new HashMap<>();
    private final Map<String, YamlSection> presets = new TreeMap<>();
    private final Map<String, Set<String>> dependencies = new HashMap<>();

    void add(String ns, String group, YamlSection y) {
        if (GROUPS.contains(group) || group.equals("pack")) rejectPrivateNames(y, y.rawMap());
        documents.add(new Document(ns, group, y));
        if (group.equals("phase") || group.equals("spread") || group.equals("lang")) return;
        if (ns.equals("ob")) throw error(y, "namespace", "ob 保留给宿主能力");
        if (group.equals("pack")) {
            mappings(y, "exports", "assets");
            keys(y.section("exports"), "features", "assets", "environments");
            if (packs.putIfAbsent(ns, y) != null) throw error(y, "namespace", "重复包 " + ns);
            return;
        }
        String id = identifier(y, text(y, "id"));
        String key = ns + ":" + id;
        var target = group.equals("presets") ? presets : definitions;
        if (target.putIfAbsent(group.equals("presets") ? key : group + "/" + key, y) != null) {
            throw error(y, "id", "重复定义 " + key);
        }
    }

    private static void rejectPrivateNames(YamlSection y, Object value) {
        if (value instanceof Map<?, ?> rows) {
            for (var row : rows.entrySet()) {
                if (row.getKey().toString().contains("__")) throw error(y, row.getKey().toString(), "双下划线为内部保留");
                if (!Set.of("name", "description").contains(row.getKey())) rejectPrivateNames(y, row.getValue());
            }
        } else if (value instanceof List<?> list) {
            for (var item : list) rejectPrivateNames(y, item);
        } else if (value instanceof String s && INTERNAL.matcher(s).find()) {
            throw error(y, "", "不能使用内部名称 " + s);
        }
    }

    static String identifier(YamlSection y, String id) {
        if (!ID.matcher(id).matches() || id.contains("__")) throw error(y, id, "须使用小写标识符，双下划线为内部保留");
        return id;
    }

    static String namespace(String name) {
        int pos = name.indexOf(':');
        if (pos < 1 || pos + 1 == name.length()) throw new IllegalArgumentException("需要 namespace:id 形式的引用 " + name);
        return name.substring(0, pos);
    }

    void language(String namespace, String file, YamlSection messages) {
        String locale = file.endsWith(".yml") ? file.substring(0, file.length() - 4) : file;
        if (!locale.matches("[a-z]{2,3}_[a-z]{2,4}")) throw error(messages, "", "语言文件名应为 zh_cn.yml 等");
        add(namespace, "lang", messages.withEntries(Map.of("locale", locale, "messages", messages.rawMap())));
    }

    static YamlSection phase(String ns, String rel, YamlSection y) {
        if (!y.contains("id")) throw error(y, "id", "请声明稳定阶段 ID " + rel);
        return y.withValue("id", ns + ":" + identifier(y, text(y, "id")));
    }

    Map<String, OneBlockPack> compile() {
        validate();
        var environments = new HashMap<String, Environment>();
        var result = new TreeMap<String, OneBlockPack>();
        for (String id : presets.keySet()) {
            var env = environments.computeIfAbsent(namespace(id), ns -> environment(ns, null));
            result.put(id, build(id, env, OneBlockContract.wrap(id, env.contract)));
        }
        return Map.copyOf(result);
    }

    OneBlockPack recover(String id, byte[] contract) {
        validate();
        String[] target = id.split("/", 2);
        var env = environment(namespace(target[0]), contract);
        var preset = presets.get(target[0]);
        if (preset == null) throw new IllegalArgumentException("未定义预设 " + target[0]);
        var presetsByBoard = OneBlockBoards.split(this, namespace(target[0]), preset);
        String name = target.length == 1 ? first(presetsByBoard) : target[1];
        var root = presetsByBoard.get(name);
        if (root == null) throw new IllegalArgumentException("未声明运行空间 " + name);
        var content = board(target[0], name, root);
        content.contract = contract;
        return new OneBlockPack(target[0], env.phases, content, env.spread);
    }

    private static String first(Map<String, YamlSection> boards) {
        return boards.containsKey("main") ? "main" : boards.keySet().iterator().next();
    }

    private OneBlockPack build(String id, Environment env, byte[] contract) {
        var content = assemble(id);
        content.contract = contract;
        for (var child : content.children.values()) {
            child.contract = OneBlockContract.wrap(id + "/" + child.board, env.contract);
        }
        return new OneBlockPack(id, env.phases, content, env.spread);
    }

    private Environment environment(String ns, byte[] stored) {
        var packages = closure(ns, new HashSet<>());
        var diag = new ConfigDiagnostics();
        var stages = new java.util.ArrayList<PhaseSource>();
        var spreads = new java.util.ArrayList<SpreadConfig>();
        var selected = new java.util.ArrayList<Map<String, Object>>();
        for (var doc : documents) {
            if (!packages.contains(doc.namespace)) continue;
            var y = doc.body;
            if (stored == null) selected.add(doc.snapshot());
            if (doc.group.equals("phase")) {
                stages.add(new PhaseSource(text(y, "id"), y.sourceName() + "#" + stages.size(), y));
            } else if (doc.group.equals("spread")) {
                var spread = OneBlockSpreadConfig.CODEC.decode(y, diag);
                if (spread != null) spreads.add(spread);
            }
        }
        var spread = OneBlockSpreadConfig.merge(spreads, diag);
        diag.throwIfErrors("oneblock-spread/" + ns);
        var phases = OneBlockPhasePack.compileValidated(stages);
        return new Environment(phases, spread, stored == null ? OneBlockContract.encode(selected) : stored);
    }

    OneBlockContent assemble(String key) {
        var root = presets.get(key);
        if (root == null) throw new IllegalArgumentException("未定义预设 " + key);
        var boards = OneBlockBoards.split(this, namespace(key), root);
        String first = first(boards);
        var result = board(key, first, boards.get(first));
        for (var item : boards.entrySet()) {
            if (!item.getKey().equals(first)) result.children.put(item.getKey(), board(key, item.getKey(), item.getValue()));
        }
        return result;
    }

    private OneBlockContent board(String key, String board, YamlSection root) {
        var source = new OneBlockContent();
        var ns = namespace(key);
        source.board = board;
        String space = root.contains("storage") ? identifier(root, text(root, "storage")) : key.substring(ns.length() + 1);
        source.storage = ns + ":" + space + "/" + board;
        for (String pack : closure(ns, new HashSet<>())) {
            var assets = packs.get(pack).section("assets");
            for (String id : assets.keys()) {
                var row = assets.section(id);
                String name = local(pack, identifier(assets, id));
                source.resources.put(name, row);
                source.assets.put(pack + ":" + id, name);
            }
        }
        var packages = closure(ns, new HashSet<>());
        for (var doc : documents) {
            if (doc.group.equals("lang") && packages.contains(doc.namespace)) {
                source.language(doc.namespace, text(doc.body, "locale"), doc.body.section("messages"));
            }
        }
        new OneBlockComposition(this, source, key).assemble(root);
        return source;
    }

    private void validate() {
        if (presets.isEmpty() || presets.size() > 32) throw new IllegalArgumentException("需要 1 至 32 个预设");
        packs.forEach((ns, y) -> {
            closure(ns, new HashSet<>());
            var exports = y.section("exports");
            for (var group : exports.keys()) {
                for (String id : ids(exports, group)) resolve(ns, group, ns + ":" + id, y);
            }
        });
    }

    private Set<String> closure(String ns, Set<String> stack) {
        var cached = dependencies.get(ns);
        if (cached != null) return cached;
        var y = packs.get(ns);
        if (y == null) throw new IllegalArgumentException("依赖包未加载 " + ns);
        if (!stack.add(ns) || stack.size() > 32) throw error(y, "requires", "依赖成环或过深 " + stack);
        var result = new java.util.TreeSet<String>();
        result.add(ns);
        for (String parent : ids(y, "requires")) result.addAll(closure(parent, stack));
        stack.remove(ns);
        dependencies.put(ns, result);
        return result;
    }

    boolean missing(String ns, String group, String name, YamlSection from) {
        String owner = namespace(name);
        identifier(from, name.substring(owner.length() + 1));
        if (!owner.equals(ns) && !ids(packs.get(ns), "requires").contains(owner)) throw error(from, "use", "未声明依赖 " + owner);
        return !definitions.containsKey(group + "/" + name);
    }

    YamlSection resolve(String ns, String group, String name, YamlSection from) {
        String owner = namespace(name);
        var pack = packs.get(owner);
        if (pack == null) throw error(from, "use", "未加载包 " + owner);
        String id = name.substring(owner.length() + 1);
        var row = group.equals("assets") ? pack.section("assets." + id) : definitions.get(group + "/" + name);
        if (row == null || row.isEmpty()) throw error(from, "use", "未定义 " + group + " " + name);
        if (!owner.equals(ns)) {
            boolean visible = group.equals("games") ? flag(row, "export", false) : ids(pack.section("exports"), group).contains(id);
            if (!visible || !ids(packs.get(ns), "requires").contains(owner)) throw error(from, "use", "未授权 " + name);
        }
        return row;
    }

    static String local(String ns, String id) {
        return ns + "__0_" + id;
    }
}

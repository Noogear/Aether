package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Per-preset compiler data. This intermediate form is never loaded as a content pack. */
final class OneBlockContent {
    static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,95}");
    private final Map<String, Map<String, YamlSection>> groups = new HashMap<>();
    final Map<String, String> identities = new TreeMap<>();
    final Map<String, YamlSection> resources = new TreeMap<>();
    final Map<String, String> assets = new TreeMap<>();
    record Parameter(String asset, int value) {}
    final List<Parameter> pins = new java.util.ArrayList<>();
    final Map<String, OneBlockEntries.Entry> declared = new TreeMap<>();
    final Map<String, OneBlockEntries.Entry> entries = new TreeMap<>();
    final Set<String> missing = new java.util.TreeSet<>();
    final Map<String, Boolean> mounts = new TreeMap<>();
    final Map<String, String> activation = new TreeMap<>();
    private final Map<String, YamlNode> constants = new TreeMap<>();
    private final Map<String, YamlNode> formulas = new TreeMap<>();
    private final Map<String, YamlNode> tables = new TreeMap<>();
    String board = "main";
    String storage = "";
    final Map<String, OneBlockContent> children = new TreeMap<>();
    byte[] contract = new byte[0];

    void declare(String name, OneBlockEntries.Entry entry, boolean enabled) {
        if (declared.putIfAbsent(name, entry) != null) throw new IllegalArgumentException("重复入口 " + name);
        if (enabled) entries.put(name, entry);
    }

    void add(String group, String id, YamlSection row) {
        if (!ID.matcher(id).matches() || row.isEmpty()) throw error(row, "", "无效 ID 或空定义 " + id);
        var target = groups.computeIfAbsent(group, ignored -> new TreeMap<>());
        if (target.putIfAbsent(id, row) != null) throw error(row, "", "重复定义 " + group + "." + id);
    }

    void appendRewards(String group, String id, List<Map<String, Object>> additions) {
        var row = require(group, id);
        var values = new java.util.ArrayList<Map<String, Object>>();
        for (var grant : OneBlockRewards.list(row, "grants")) values.add(grant.rawMap());
        values.addAll(additions);
        var next = new LinkedHashMap<>(row.rawMap());
        next.put("grants", values);
        groups.get(group).put(id, row.withEntries(next));
    }

    final List<OneBlockComposition.Instance> disabledAttachments = new java.util.ArrayList<>();

    void gateChallenge(String name, String when) {
        var row = require("challenges", name);
        var fields = new LinkedHashMap<>(row.rawMap());
        fields.put("when", OneBlockBindings.and(row.string("when", "1"), when));
        groups.get("challenges").put(name, row.withEntries(fields));
    }

    void attach(String group, String id, String field, Object value) {
        var row = require(group, id);
        if (row.contains(field)) throw error(row, field, "重复装配");
        var fields = new LinkedHashMap<>(row.rawMap());
        fields.put(field, value);
        groups.get(group).put(id, row.withEntries(fields));
    }

    final Map<String, Map<String, Component>> translations = new TreeMap<>();

    void language(String namespace, String locale, YamlSection messages) {
        for (String id : messages.keys()) {
            String key = namespace + ":" + OneBlockCatalog.identifier(messages, id);
            var values = translations.computeIfAbsent(key, ignored -> new TreeMap<>());
            if (values.putIfAbsent(locale, compileLabel(messages, id)) != null) {
                throw error(messages, id, "重复译文 " + key + " " + locale);
            }
        }
    }

    private static Component compileLabel(YamlSection messages, String id) {
        return MiniMessage.miniMessage().deserialize(text(messages, id));
    }

    void collectMath(YamlSection math) {
        keys(math, "constants", "formulas", "tables");
        for (String part : math.keys()) {
            var sub = math.section(part);
            if (sub.isEmpty()) throw error(math, part, "需要非空的 ID 映射");
            var target = part.equals("constants") ? constants : (part.equals("formulas") ? formulas : tables);
            for (String id : sub.keys()) {
                if (!ID.matcher(id).matches()) throw error(sub, id, "无效数学符号 ID");
                if (target.containsKey(id)) throw error(sub, id, "重复数学定义");
                target.put(id, Objects.requireNonNull(sub.asNode().entries().get(id)));
            }
        }
    }

    Map<String, YamlSection> all(String group) { return groups.getOrDefault(group, Map.of()); }
    Map<String, YamlNode> constants() { return Collections.unmodifiableMap(constants); }
    Map<String, YamlNode> formulas() { return Collections.unmodifiableMap(formulas); }
    Map<String, YamlNode> tables() { return Collections.unmodifiableMap(tables); }

    Map<String, String> labels() {
        var names = new LinkedHashMap<String, String>();
        for (String group : OneBlockSymbols.LABEL_GROUPS) {
            all(group).forEach((id, y) -> {
                if (y.contains("name")) names.put(OneBlockSymbols.key(group, id), text(y, "name"));
            });
        }
        return Map.copyOf(names);
    }

    YamlSection require(String group, String key) {
        var entry = all(group).get(key);
        if (entry == null) throw new IllegalArgumentException("缺少 " + group + "." + key);
        return entry;
    }

    static IllegalArgumentException error(YamlSection y, String key, String message) {
        return new IllegalArgumentException(y.spanOf(key).format() + " " + y.fullPath(key) + " " + message);
    }

    static IllegalArgumentException error(YamlNode node, String message) {
        return new IllegalArgumentException(node.span().format() + " " + node.path() + " " + message);
    }

    static void mappings(YamlSection y, String... names) {
        for (String key : names) {
            if (y.contains(key) && !(y.node(key) instanceof YamlNode.Mapping)) throw error(y, key, "需要映射对象");
        }
    }

    static void keys(YamlSection y, String... allowed) {
        var valid = Set.of(allowed);
        for (String key : y.keys()) if (!valid.contains(key)) throw error(y, key, "未知字段");
    }

    static <T> T field(YamlSection y, String key, YamlCodec<T> codec) {
        var diag = new ConfigDiagnostics();
        var value = y.asNode().reader(diag).req(key, codec);
        diag.throwIfErrors(y.fullPath(key));
        return Objects.requireNonNull(value);
    }

    static <T> T decode(YamlNode node, YamlCodec<T> codec) {
        var diag = new ConfigDiagnostics();
        var value = codec.decode(node, diag);
        diag.throwIfErrors(node.path());
        return Objects.requireNonNull(value);
    }

    static String text(YamlSection y, String key) { return field(y, key, YamlCodec.NON_BLANK_STRING); }

    static boolean flag(YamlSection y, String key, boolean fallback) {
        return y.contains(key) ? field(y, key, YamlCodec.BOOL) : fallback;
    }

    static int number(YamlSection y, String key, int min, int max) {
        return field(y, key, YamlCodec.intRange(min, max));
    }

    static List<String> ids(YamlSection y, String key) {
        return y.contains(key) ? field(y, key, YamlCodec.listOf(YamlCodec.NON_BLANK_STRING)) : List.of();
    }

    static void meta(YamlSection y, String... allowed) {
        var valid = new HashSet<>(List.of(allowed));
        valid.addAll(List.of("enabled", "active-when"));
        for (String key : y.keys()) if (!valid.contains(key)) throw error(y, key, "未知字段");
    }

    static void typed(YamlSection y, String... allowed) {
        var valid = new HashSet<>(List.of(allowed));
        valid.addAll(List.of("kind", "enabled", "active-when"));
        for (String key : y.keys()) if (!valid.contains(key)) throw error(y, key, "未知字段");
    }

    static void named(YamlSection y, String... allowed) {
        var valid = new HashSet<>(List.of(allowed));
        valid.addAll(List.of("kind", "name", "scope", "enabled", "active-when"));
        if (!Set.of("counter", "currency").contains(text(y, "kind"))) {
            valid.add("debug");
            flag(y, "debug", false);
        }
        for (String key : y.keys()) if (!valid.contains(key)) throw error(y, key, "未知字段");
    }

    Set<String> enabledMounts() {
        var enabled = new HashSet<String>();
        mounts.forEach((name, on) -> {
            if (on && !name.equals("environment")) enabled.add(name);
        });
        return Set.copyOf(enabled);
    }
}

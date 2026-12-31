package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;

/** Compile-time value passing. Only numeric terms may enter formula text. */
final class OneBlockBindings {
    static final java.util.Set<String> RESOURCE_TYPES = java.util.Set.of("currency", "counter");
    private static final Pattern PARAM = Pattern.compile("\\bparam\\.[a-z][a-z0-9_]*\\b");
    private final Map<String, Object> values = new LinkedHashMap<>();
    private final OneBlockContent source;
    private final OneBlockCatalog catalog;
    private final String owner;

    OneBlockBindings(OneBlockContent source, OneBlockCatalog catalog, String owner) {
        this.catalog = catalog;
        this.owner = owner;
        this.source = source;
    }

    YamlSection bind(YamlSection def, YamlSection args, String prefix, String author) {
        var params = def.section("params");
        for (String id : args.keys()) if (!params.contains(id)) throw error(args, id, "未声明的参数");
        var expressions = new java.util.HashMap<String, Object>();
        for (String id : params.keys()) {
            OneBlockCatalog.identifier(params, id);
            var schema = params.section(id);
            String type = schemaType(schema);
            boolean supplied = args.contains(id);
            if (!supplied && !schema.contains("default")) throw error(args, id, "缺少必填参数");
            Object value = schema.contains("default") ? read(schema, schema, "default", type, author, !supplied) : null;
            if (supplied) value = read(schema, args, id, type, owner, true);
            if (schema.contains("bind")) value = pin(schema, prefix, id, value);
            values.put("param." + id, value);
            expressions.put("param." + id, value);
        }
        return def.bindScalars("ref", values, s -> replace(s, PARAM, expressions, def));
    }

    private static String schemaType(YamlSection schema) {
        String type = text(schema, "type");
        if (type.equals("int")) keys(schema, "type", "min", "max", "default", "bind");
        else if (type.equals("number")) keys(schema, "type", "min", "max", "default");
        else if (RESOURCE_TYPES.contains(type)) keys(schema, "type", "scope", "default");
        else keys(schema, "type", "default");
        return type;
    }

    private Object pin(YamlSection schema, String prefix, String id, Object value) {
        if (prefix.isEmpty() || !"run".equals(text(schema, "bind")) || !(value instanceof Integer i) || i < 1) {
            throw error(schema, "bind", "轮内绑定仅适用于组件的正整数参数");
        }
        var name = prefix + "__bound_" + id;
        counter(source, name, schema, "run");
        source.pins.add(new Parameter(name, i));
        return "(asset." + name + " > 0 ? asset." + name + " : " + i + ")";
    }

    static void counter(OneBlockContent source, String name, YamlSection y, String scope) {
        source.add("assets", name, y.withEntries(Map.of("kind", "counter", "scope", scope)));
    }

    private Object read(YamlSection schema, YamlSection row, String key, String type, String namespace, boolean materialize) {
        if (RESOURCE_TYPES.contains(type)) return resource(schema, row, key, type, namespace, materialize);
        return switch (type) {
            case "int" -> number(row, key, minimum(schema), maximum(schema));
            case "number" -> {
                double min = schema.contains("min") ? field(schema, "min", YamlCodec.doubleRange(-1e12, 1e12)) : -1e12;
                double max = schema.contains("max") ? field(schema, "max", YamlCodec.doubleRange(min, 1e12)) : 1e12;
                yield field(row, key, YamlCodec.doubleRange(min, max));
            }
            case "bool" -> field(row, key, YamlCodec.BOOL);
            case "id" -> OneBlockCatalog.identifier(row, text(row, key));
            default -> throw error(schema, "type", "参数类型应为 int、number、bool、currency、counter 或 id");
        };
    }

    static int minimum(YamlSection schema) {
        return schema.contains("min") ? number(schema, "min", Integer.MIN_VALUE, Integer.MAX_VALUE) : Integer.MIN_VALUE;
    }

    static int maximum(YamlSection schema) {
        return schema.contains("max") ? number(schema, "max", minimum(schema), Integer.MAX_VALUE) : Integer.MAX_VALUE;
    }

    String resource(YamlSection schema, YamlSection row, String key, String kind) {
        return resource(schema, row, key, kind, owner, true);
    }

    private String resource(YamlSection schema, YamlSection row, String key, String kind, String namespace, boolean materialize) {
        String name = text(row, key);
        if (source.assets.containsKey(namespace + ":" + name)) name = namespace + ":" + name;
        YamlSection asset;
        if (name.contains(":")) {
            catalog.resolve(namespace, "assets", name, row);
            var local = source.assets.get(name);
            if (local == null) throw error(row, key, "无效或未声明的资产引用 " + name);
            var pending = materialize ? source.resources.remove(local) : source.resources.get(local);
            if (materialize && pending != null) source.add("assets", local, pending);
            name = local;
            asset = pending != null ? pending : source.require("assets", name);
        } else {
            asset = source.require("assets", name);
        }
        String scope = schema.string("scope", "any");
        if (!kind.equals(text(asset, "kind")) || !scope.equals("any") && !scope.equals(asset.string("scope", "player"))) {
            throw error(row, key, "资产类型或作用域不符 " + kind + "/" + scope);
        }
        return name;
    }

    static String replace(String value, Pattern names, Map<String, ?> bindings, YamlSection row) {
        return names.matcher(value).replaceAll(m -> {
            Object bound = bindings.get(m.group());
            if (bound == null) throw error(row, "", "未绑定变量 " + m.group());
            if (bound instanceof Boolean b) return b ? "1" : "0";
            if (names == PARAM && bound instanceof String s && !s.startsWith("(")) {
                throw error(row, "", "资源引用必须使用 {ref: " + m.group() + "}");
            }
            return Matcher.quoteReplacement("(" + bound + ")");
        });
    }

    static String and(String left, String right) {
        if (left.equals("1") || left.equals(right)) return right;
        if (right.equals("1")) return left;
        return "(" + left + ") && (" + right + ")";
    }
}

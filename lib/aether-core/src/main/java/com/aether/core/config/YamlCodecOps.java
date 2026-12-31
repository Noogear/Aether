package com.aether.core.config;

import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** Package-private decoding helpers backing {@link YamlCodec}. */
final class YamlCodecOps {

    private YamlCodecOps() {}

    static @Nullable String decodeString(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) return scalar.asString();
        diag.error(node.span(), node.path(), "Expected scalar string");
        return null;
    }

    static @Nullable Boolean decodeBool(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) {
            if (scalar.value() instanceof Boolean bool) return bool;
            String trimmed = scalar.asString().strip();
            if ("true".equalsIgnoreCase(trimmed)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(trimmed)) return Boolean.FALSE;
        }
        diag.error(node.span(), node.path(), "Expected boolean ('true' or 'false')");
        return null;
    }

    static @Nullable Integer decodeInt(YamlNode node, ConfigDiagnostics diag) {
        Long val = decodeLong(node, diag);
        if (val == null) return null;
        if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
            diag.error(node.span(), node.path(), "Integer out of range: " + val);
            return null;
        }
        return val.intValue();
    }

    static @Nullable Long decodeLong(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) {
            Object raw = scalar.value();
            if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
                return ((Number) raw).longValue();
            }
            if (raw instanceof String str && !str.isBlank()) {
                Long parsed = parseLongOrNull(str.strip());
                if (parsed != null) return parsed;
            }
        }
        diag.error(node.span(), node.path(), "Expected integer value");
        return null;
    }

    static @Nullable Float decodeFloat(YamlNode node, ConfigDiagnostics diag) {
        Double parsed = decodeDouble(node, diag);
        if (parsed == null) return null;
        float val = parsed.floatValue();
        if (!Float.isFinite(val)) {
            diag.error(node.span(), node.path(), "Float value out of finite range: " + parsed);
            return null;
        }
        return val;
    }

    static @Nullable Double decodeDouble(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) {
            Object raw = scalar.value();
            if (raw instanceof Number num && Double.isFinite(num.doubleValue())) return num.doubleValue();
            if (raw instanceof String str && !str.isBlank()) {
                Double parsed = parseFiniteDoubleOrNull(str.strip());
                if (parsed != null) return parsed;
            }
        }
        diag.error(node.span(), node.path(), "Expected finite number");
        return null;
    }

    private static @Nullable Long parseLongOrNull(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static @Nullable Double parseFiniteDoubleOrNull(String value) {
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static <E extends Enum<E>> @Nullable E decodeEnum(Class<E> enumType, YamlNode node, ConfigDiagnostics diag) {
        String raw = decodeString(node, diag);
        if (raw == null) return null;
        return parseEnumToken(enumType, raw, node.span(), node.path(), diag);
    }

    static <E extends Enum<E>> @Nullable E parseEnumToken(
            Class<E> enumType, String raw, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String normalized = YamlKeyOps.normalize(raw);
        List<String> names = new ArrayList<>();
        for (E constant : EnumSet.allOf(enumType)) {
            if (YamlKeyOps.normalize(constant.name()).equals(normalized)) return constant;
            names.add(constant.name());
        }
        String hint = ConfigDiagnostics.closestMatch(raw.strip(), names);
        diag.error(span, path, "Unknown value '" + raw + "' (allowed: " + String.join(", ", names) + ")"
                + (hint != null ? ". Did you mean '" + hint + "'?" : ""));
        return null;
    }

    static <E> @Nullable List<E> decodeList(YamlCodec<E> elemCodec, YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "Expected YAML list");
            return null;
        }
        List<E> out = new ArrayList<>(seq.size());
        for (int i = 0, n = seq.size(); i < n; i++) {
            E val = elemCodec.decode(seq.get(i), diag);
            if (val != null) out.add(val);
        }
        return List.copyOf(out);
    }

    static <V> @Nullable Map<String, V> decodeMap(YamlCodec<V> valueCodec, YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping");
            return null;
        }
        Map<String, V> out = new LinkedHashMap<>();
        for (var entry : mapping.entries().entrySet()) {
            V val = valueCodec.decode(entry.getValue(), diag);
            if (val != null) out.put(entry.getKey(), val);
        }
        return Collections.unmodifiableMap(out);
    }

    static <V> @Nullable Map<Character, V> decodeCharMap(
            YamlCodec<V> valueCodec, YamlNode node, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping");
            return null;
        }
        Map<Character, V> out = new LinkedHashMap<>();
        for (var entry : mapping.entries().entrySet()) {
            String key = entry.getKey();
            if (key.length() != 1) {
                diag.error(entry.getValue().span(), entry.getValue().path(), "Key must be 1 character, got '" + key + "'");
                continue;
            }
            V val = valueCodec.decode(entry.getValue(), diag);
            if (val != null) out.put(key.charAt(0), val);
        }
        return Collections.unmodifiableMap(out);
    }

    static <E extends Enum<E>, V> @Nullable Map<E, V> decodeEnumKeyMap(
            Class<E> keyType, YamlCodec<V> valueCodec, YamlNode node, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping");
            return null;
        }
        Map<E, V> out = new EnumMap<>(keyType);
        for (var entry : mapping.entries().entrySet()) {
            YamlNode valNode = entry.getValue();
            E key = parseEnumToken(keyType, entry.getKey(), valNode.span(), valNode.path(), diag);
            if (key == null) continue;
            V val = valueCodec.decode(valNode, diag);
            if (val != null) out.put(key, val);
        }
        return Collections.unmodifiableMap(out);
    }

    static <T> @Nullable T decodeEither(
            YamlCodec<T> first, YamlCodec<T> second, YamlNode node, ConfigDiagnostics diag
    ) {
        ConfigDiagnostics firstDiag = diag.fork();
        T firstVal = first.decode(node, firstDiag);
        if (!firstDiag.hasErrors() && firstVal != null) {
            diag.merge(firstDiag);
            return firstVal;
        }
        ConfigDiagnostics secondDiag = diag.fork();
        T secondVal = second.decode(node, secondDiag);
        if (!secondDiag.hasErrors() && secondVal != null) {
            diag.merge(secondDiag);
            return secondVal;
        }
        diag.merge(firstDiag.errorCount() <= secondDiag.errorCount() ? firstDiag : secondDiag);
        return null;
    }

    static <T> YamlCodec<T> lazy(Supplier<YamlCodec<T>> supplier) {
        return new YamlCodec<>() {
            private volatile @Nullable YamlCodec<T> resolved;

            @Override
            public @Nullable T decode(YamlNode node, ConfigDiagnostics diagnostics) {
                YamlCodec<T> target = resolved;
                if (target == null) {
                    target = java.util.Objects.requireNonNull(supplier.get(), "lazy codec supplier returned null");
                    resolved = target;
                }
                return target.decode(node, diagnostics);
            }
        };
    }

    static <T> @Nullable T decodeDispatch(
            String typeField, AetherRegistry<YamlCodec<? extends T>> registry, @Nullable String defaultType,
            YamlNode node, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping");
            return null;
        }
        String rawTypeKey = YamlKeyOps.findRawKey(mapping.section(), typeField);
        YamlNode typeNode = rawTypeKey != null ? mapping.childTrusted(rawTypeKey) : null;
        String rawType = typeNode != null ? decodeString(typeNode, diag) : defaultType;
        if (rawType == null || rawType.isBlank()) {
            diag.error(node.span(), mapping.section().fullPathTrusted(typeField), "Missing required type key '" + typeField + "'");
            return null;
        }
        YamlCodec<? extends T> codec = findAdaptive(registry, rawType);
        if (codec != null) {
            YamlSection stripped = rawTypeKey != null ? mapping.section().withoutKey(rawTypeKey) : mapping.section();
            return codec.decode(YamlNode.Mapping.trusted(stripped, mapping.span(), mapping.path()), diag);
        }
        String hint = ConfigDiagnostics.closestMatch(rawType, registry.primaryKeyPaths());
        SourceSpan span = typeNode != null ? typeNode.span() : node.span();
        String path = typeNode != null ? typeNode.path() : mapping.section().fullPathTrusted(typeField);
        diag.error(span, path, "Unknown type '" + rawType + "'" + (hint != null ? ". Did you mean '" + hint + "'?" : ""));
        return null;
    }

    static <T> @Nullable T findAdaptive(AetherRegistry<T> registry, String rawKey) {
        T direct = registry.find(rawKey);
        if (direct != null) return direct;
        String norm = YamlKeyOps.normalize(rawKey);
        for (AetherRegistry.Entry<T> entry : registry.entries()) {
            if (matchesAdaptive(entry.primaryKey(), norm)) return entry.value();
            for (AssetKey alias : entry.aliases()) {
                if (matchesAdaptive(alias, norm)) return entry.value();
            }
        }
        return null;
    }

    private static boolean matchesAdaptive(AssetKey key, String norm) {
        return YamlKeyOps.normalize(key.shortKey()).equals(norm)
                || YamlKeyOps.normalize(key.asString()).equals(norm);
    }

    private record RecordSchema<R>(
            List<YamlCodec.Field<?>> fields,
            String[] normalizedKeys,
            Set<String> declaredKeys,
            Set<String> declaredNorm,
            Function<@Nullable Object[], R> ctor
    ) {
        Map<String, String> index(YamlNode.Mapping mapping, ConfigDiagnostics diag) {
            var index = mapping.indexAdaptiveKeys(diag);
            if (diag.exactRecordKeys) mapping.rejectUnknownKeys(declaredKeys, diag);
            else YamlKeyOps.warnUnknownKeys(mapping.section(), index, declaredKeys, declaredNorm, diag);
            return index;
        }
    }

    static <R> YamlCodec<R> recordCodec(List<YamlCodec.Field<?>> fields, Function<@Nullable Object[], R> ctor) {
        int count = fields.size();
        String[] normalizedKeys = new String[count];
        Set<String> allowed = new LinkedHashSet<>(count);
        Set<String> allowedNorm = new HashSet<>(count);
        for (int i = 0; i < count; i++) {
            String key = fields.get(i).key();
            String norm = YamlKeyOps.normalize(key);
            normalizedKeys[i] = norm;
            allowed.add(key);
            allowedNorm.add(norm);
        }
        RecordSchema<R> schema = new RecordSchema<>(fields, normalizedKeys, Set.copyOf(allowed), Set.copyOf(allowedNorm), ctor);
        return (node, diag) -> decodeRecord(node, diag, schema);
    }

    private static <R> @Nullable R decodeRecord(YamlNode node, ConfigDiagnostics diag, RecordSchema<R> schema) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping");
            return null;
        }
        int errorsBefore = diag.errorCount();
        var keyIndex = schema.index(mapping, diag);
        List<YamlCodec.Field<?>> fields = schema.fields();
        String[] normalizedKeys = schema.normalizedKeys();
        @Nullable Object[] values = new Object[fields.size()];
        boolean failed = diag.errorCount() > errorsBefore;
        for (int i = 0, n = fields.size(); i < n; i++) {
            YamlCodec.Field<?> field = fields.get(i);
            String actualKey = keyIndex.get(normalizedKeys[i]);
            YamlNode child = actualKey != null ? mapping.childTrusted(actualKey) : null;
            if (child == null) {
                if (field.required()) {
                    diag.error(mapping.span(), mapping.section().fullPathTrusted(field.key()),
                            "Missing required field '" + field.key() + "'");
                    failed = true;
                } else {
                    values[i] = field.defaultValue();
                }
                continue;
            }
            Object decoded = field.codec().decode(child, diag);
            if (decoded == null) failed = true;
            else values[i] = decoded;
        }
        if (failed || diag.exactRecordKeys && diag.errorCount() > errorsBefore) return null;
        return schema.ctor().apply(values);
    }
}

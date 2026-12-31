package com.aether.core.config;

import com.aether.core.registry.AetherRegistry;
import org.jspecify.annotations.Nullable;

import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Declarative functional YAML codec operating on {@link YamlNode} views with multi-error
 * {@link ConfigDiagnostics} accumulation, exact {@link SourceSpan} attribution, automatic
 * unknown-key typo hints, and direct {@link AetherRegistry} polymorphic dispatch.
 *
 * @param <T> decoded immutable domain type
 */
@FunctionalInterface
public interface YamlCodec<T> {

    /** Functional decoder mapping a decoded value alongside its source node and diagnostics. */
    @FunctionalInterface
    interface ValueMapper<A, B> {
        @Nullable B apply(A value, YamlNode node, ConfigDiagnostics diagnostics);
    }

    @FunctionalInterface interface Fn3<A, B, C, R> { R apply(A a, B b, C c); }
    @FunctionalInterface interface Fn4<A, B, C, D, R> { R apply(A a, B b, C c, D d); }
    @FunctionalInterface interface Fn5<A, B, C, D, E, R> { R apply(A a, B b, C c, D d, E e); }
    @FunctionalInterface interface Fn6<A, B, C, D, E, F, R> { R apply(A a, B b, C c, D d, E e, F f); }
    @FunctionalInterface interface Fn7<A, B, C, D, E, F, G, R> { R apply(A a, B b, C c, D d, E e, F f, G g); }
    @FunctionalInterface interface Fn8<A, B, C, D, E, F, G, H, R> { R apply(A a, B b, C c, D d, E e, F f, G g, H h); }
    @FunctionalInterface interface Fn9<A, B, C, D, E, F, G, H, I, R> { R apply(A a, B b, C c, D d, E e, F f, G g, H h, I i); }
    @FunctionalInterface interface Fn10<A, B, C, D, E, F, G, H, I, J, R> {
        R apply(A a, B b, C c, D d, E e, F f, G g, H h, I i, J j);
    }

    /** Bound field specification participating in {@link #record} decoding and unknown-key checks. */
    record Field<T>(String key, YamlCodec<T> codec, boolean required, @Nullable T defaultValue) {
        public Field {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(codec, "codec");
            if (key.isBlank()) throw new IllegalArgumentException("Field key cannot be blank");
        }
    }

    YamlCodec<String> STRING = YamlCodecOps::decodeString;
    YamlCodec<String> NON_BLANK_STRING = STRING.validate(s -> !s.isBlank(), "Expected non-blank string");
    YamlCodec<Boolean> BOOL = YamlCodecOps::decodeBool;
    YamlCodec<Integer> INT = YamlCodecOps::decodeInt;
    YamlCodec<Long> LONG = YamlCodecOps::decodeLong;
    YamlCodec<Float> FLOAT = YamlCodecOps::decodeFloat;
    YamlCodec<Double> DOUBLE = YamlCodecOps::decodeDouble;
    /** RGB integer encoded as exactly six hex digits following {@code #} or {@code 0x}. */
    YamlCodec<Integer> HEX_RGB = NON_BLANK_STRING.flatMap((raw, node, diag) -> {
        String value = raw.strip();
        int offset = value.startsWith("#") ? 1 : (value.regionMatches(true, 0, "0x", 0, 2) ? 2 : 0);
        if (offset > 0 && value.length() == offset + 6 && value.chars().skip(offset).allMatch(HexFormat::isHexDigit)) {
            return HexFormat.fromHexDigits(value, offset, value.length());
        }
        diag.error(node.span(), node.path(), "Expected #RRGGBB or 0xRRGGBB: " + raw);
        return null;
    });
    YamlCodec<List<String>> STRING_LIST = listOf(STRING);

    /** Canonicalizes a schema key, enum token, or type ID by stripping {@code '-'}, {@code '_'}, and whitespace and lowercasing ASCII. */
    static String normalizeKey(String raw) {
        return YamlKeyOps.normalize(Objects.requireNonNull(raw, "raw"));
    }

    /** Decodes {@code node}, recording any schema errors into {@code diagnostics}. */
    @Nullable T decode(YamlNode node, ConfigDiagnostics diagnostics);

    /** Convenience entrypoint decoding a {@link YamlSection} root or subsection. */
    default @Nullable T decode(YamlSection section, ConfigDiagnostics diagnostics) {
        return decode(Objects.requireNonNull(section, "section").asNode(), Objects.requireNonNull(diagnostics, "diagnostics"));
    }

    /** Decodes {@code node} and throws {@link ConfigDiagnostics.ValidationException} on any error. */
    default T decodeOrThrow(YamlNode node) {
        Objects.requireNonNull(node, "node");
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        T decoded = decode(node, diagnostics);
        String source = node instanceof YamlNode.Mapping m ? m.section().sourceName() : node.span().source();
        diagnostics.throwIfErrors(source);
        return Objects.requireNonNull(decoded, "Codec returned null without recording a diagnostic error");
    }

    /** Decodes {@code section} and throws {@link ConfigDiagnostics.ValidationException} on any error. */
    default T decodeOrThrow(YamlSection section) {
        return decodeOrThrow(Objects.requireNonNull(section, "section").asNode());
    }

    /** Reads a required path in a resource with the same validation as a standalone value. */
    default T decodeOrThrow(YamlSection section, String path) {
        var node = section.node(path);
        if (node == null) throw new IllegalArgumentException("Missing field " + section.fullPath(path));
        return decodeOrThrow(node);
    }

    /** Rejects unknown or differently spelled keys in this record and its nested records. */
    default YamlCodec<T> strictRecords() {
        return (node, diag) -> {
            boolean outer = diag.exactRecordKeys;
            diag.exactRecordKeys = true;
            try {
                return decode(node, diag);
            } finally {
                diag.exactRecordKeys = outer;
            }
        };
    }

    default <R> YamlCodec<R> map(Function<T, R> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        return (node, diag) -> {
            T val = decode(node, diag);
            return val == null ? null : mapper.apply(val);
        };
    }

    default <R> YamlCodec<R> flatMap(ValueMapper<T, R> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        return (node, diag) -> {
            T val = decode(node, diag);
            return val == null ? null : mapper.apply(val, node, diag);
        };
    }

    default YamlCodec<T> validate(Predicate<T> predicate, String errorMessage) {
        Objects.requireNonNull(predicate, "predicate");
        Objects.requireNonNull(errorMessage, "errorMessage");
        return (node, diag) -> {
            T val = decode(node, diag);
            if (val == null) return null;
            if (!predicate.test(val)) {
                diag.error(node.span(), node.path(), errorMessage);
                return null;
            }
            return val;
        };
    }

    default Field<T> required(String key) { return new Field<>(key, this, true, null); }
    default Field<T> optional(String key, T defaultValue) {
        return new Field<>(key, this, false, Objects.requireNonNull(defaultValue, "defaultValue"));
    }
    /** Reads the fallback from the bundled configuration once, with the field's own codec. */
    default Field<T> optionalFrom(String key, YamlSection defaults) {
        return optional(key, decodeOrThrow(defaults, key));
    }

    default Field<@Nullable T> optionalNullable(String key) { return new Field<>(key, this, false, null); }

    static YamlCodec<Integer> intRange(int min, int max) {
        return INT.validate(v -> v >= min && v <= max, "Expected integer in [" + min + ", " + max + "]");
    }

    static YamlCodec<Long> longRange(long min, long max) {
        return LONG.validate(v -> v >= min && v <= max, "Expected long in [" + min + ", " + max + "]");
    }

    static YamlCodec<Double> doubleRange(double min, double max) {
        return DOUBLE.validate(v -> v >= min && v <= max, "Expected number in [" + min + ", " + max + "]");
    }

    static YamlCodec<Float> floatRange(float min, float max) {
        return FLOAT.validate(v -> v >= min && v <= max, "Expected number in [" + min + ", " + max + "]");
    }

    /** Decodes a single value or an ordered pair, using the same bounds for all endpoints. */
    static <N extends Comparable<N>, R> YamlCodec<R> range(YamlCodec<N> scalar, BiFunction<N, N, R> factory) {
        return (node, diag) -> {
            if (node instanceof YamlNode.Scalar) {
                N value = scalar.decode(node, diag);
                return value == null ? null : factory.apply(value, value);
            }
            if (!(node instanceof YamlNode.Mapping map)) {
                diag.error(node.span(), node.path(), "Expected a scalar or { min, max } mapping");
                return null;
            }
            var reader = map.reader(diag);
            N min = reader.req("min", scalar);
            N max = reader.req("max", scalar);
            reader.rejectUnknownKeys();
            if (min == null || max == null) return null;
            if (min.compareTo(max) > 0) {
                diag.error(map.spanOf("max"), map.fullPath("max"), "'max' (" + max + ") must be >= 'min' (" + min + ")");
                return null;
            }
            return factory.apply(min, max);
        };
    }

    /** Matches lowercase enum names exactly, retaining underscores. */
    static <E extends Enum<E>> YamlCodec<E> lowerEnum(Class<E> type) {
        return NON_BLANK_STRING.flatMap((raw, node, diag) -> {
            String name = raw.strip();
            if (!name.equals(name.toLowerCase(Locale.ROOT))) {
                diag.error(node.span(), node.path(), "Expected lowercase " + type.getSimpleName() + ": " + raw);
                return null;
            }
            try {
                return Enum.valueOf(type, name.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                diag.error(node.span(), node.path(), "Unknown " + type.getSimpleName() + ": " + raw);
                return null;
            }
        });
    }

    static <E extends Enum<E>> YamlCodec<E> enumOf(Class<E> enumType) {
        Objects.requireNonNull(enumType, "enumType");
        return (node, diag) -> YamlCodecOps.decodeEnum(enumType, node, diag);
    }

    static <E> YamlCodec<List<E>> listOf(YamlCodec<E> elementCodec) {
        Objects.requireNonNull(elementCodec, "elementCodec");
        return (node, diag) -> YamlCodecOps.decodeList(elementCodec, node, diag);
    }

    static <V> YamlCodec<Map<String, V>> mapOf(YamlCodec<V> valueCodec) {
        Objects.requireNonNull(valueCodec, "valueCodec");
        return (node, diag) -> YamlCodecOps.decodeMap(valueCodec, node, diag);
    }

    static <V> YamlCodec<Map<Character, V>> charMapOf(YamlCodec<V> valueCodec) {
        Objects.requireNonNull(valueCodec, "valueCodec");
        return (node, diag) -> YamlCodecOps.decodeCharMap(valueCodec, node, diag);
    }

    static <E extends Enum<E>, V> YamlCodec<Map<E, V>> enumKeyMapOf(Class<E> keyType, YamlCodec<V> valueCodec) {
        Objects.requireNonNull(keyType, "keyType");
        Objects.requireNonNull(valueCodec, "valueCodec");
        return (node, diag) -> YamlCodecOps.decodeEnumKeyMap(keyType, valueCodec, node, diag);
    }

    /** Routes decoding to {@code first} when {@code useFirst} matches {@code node}, else {@code second}. */
    static <T> YamlCodec<T> either(Predicate<YamlNode> useFirst, YamlCodec<T> first, YamlCodec<T> second) {
        Objects.requireNonNull(useFirst, "useFirst");
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        return (node, diag) -> useFirst.test(node) ? first.decode(node, diag) : second.decode(node, diag);
    }

    /** Tries {@code first}, falling back to {@code second} when {@code first} fails. */
    static <T> YamlCodec<T> either(YamlCodec<T> first, YamlCodec<T> second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        return (node, diag) -> YamlCodecOps.decodeEither(first, second, node, diag);
    }

    /** Defers codec construction for recursive schemas (thread-safe memoization). */
    static <T> YamlCodec<T> lazy(Supplier<YamlCodec<T>> supplier) {
        return YamlCodecOps.lazy(Objects.requireNonNull(supplier, "supplier"));
    }

    /** Dispatches polymorphic mapping nodes by {@code typeField} against a live {@link AetherRegistry}. */
    static <T> YamlCodec<T> dispatch(
            String typeField, AetherRegistry<YamlCodec<? extends T>> registry, @Nullable String defaultType
    ) {
        Objects.requireNonNull(typeField, "typeField");
        Objects.requireNonNull(registry, "registry");
        return (node, diag) -> YamlCodecOps.decodeDispatch(typeField, registry, defaultType, node, diag);
    }

    /** Looks up an {@link AetherRegistry} entry adaptively ignoring {@code -}, {@code _}, spaces, and ASCII case. */
    static <T> @Nullable T findAdaptive(AetherRegistry<T> registry, String rawKey) {
        return YamlCodecOps.findAdaptive(Objects.requireNonNull(registry, "registry"), Objects.requireNonNull(rawKey, "rawKey"));
    }

    /** Decodes a YAML mapping via a tracked {@link YamlFieldReader} with automatic unknown-key checks. */
    static <T> YamlCodec<T> mapping(String expectedMessage, Function<YamlFieldReader, @Nullable T> decoder) {
        Objects.requireNonNull(expectedMessage, "expectedMessage");
        Objects.requireNonNull(decoder, "decoder");
        return (node, diag) -> {
            if (node instanceof YamlNode.Mapping map) return map.read(diag, decoder);
            diag.error(node.span(), node.path(), expectedMessage);
            return null;
        };
    }

    @SuppressWarnings("unchecked")
    static <A, B, R> YamlCodec<R> record(Field<A> f1, Field<B> f2, BiFunction<A, B, R> ctor) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2), a -> ctor.apply((A) a[0], (B) a[1]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, R> YamlCodec<R> record(Field<A> f1, Field<B> f2, Field<C> f3, Fn3<A, B, C, R> ctor) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3), a -> ctor.apply((A) a[0], (B) a[1], (C) a[2]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, R> YamlCodec<R> record(Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Fn4<A, B, C, D, R> ctor) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4), a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, E, R> YamlCodec<R> record(
            Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Field<E> f5, Fn5<A, B, C, D, E, R> ctor
    ) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4, f5),
                a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3], (E) a[4]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, E, F, R> YamlCodec<R> record(
            Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Field<E> f5, Field<F> f6, Fn6<A, B, C, D, E, F, R> ctor
    ) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4, f5, f6),
                a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3], (E) a[4], (F) a[5]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, E, F, G, R> YamlCodec<R> record(
            Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Field<E> f5, Field<F> f6, Field<G> f7,
            Fn7<A, B, C, D, E, F, G, R> ctor
    ) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4, f5, f6, f7),
                a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3], (E) a[4], (F) a[5], (G) a[6]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, E, F, G, H, R> YamlCodec<R> record(
            Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Field<E> f5, Field<F> f6, Field<G> f7, Field<H> f8,
            Fn8<A, B, C, D, E, F, G, H, R> ctor
    ) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4, f5, f6, f7, f8),
                a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3], (E) a[4], (F) a[5], (G) a[6], (H) a[7]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, E, F, G, H, I, R> YamlCodec<R> record(
            Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Field<E> f5, Field<F> f6,
            Field<G> f7, Field<H> f8, Field<I> f9,
            Fn9<A, B, C, D, E, F, G, H, I, R> ctor
    ) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4, f5, f6, f7, f8, f9),
                a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3], (E) a[4], (F) a[5], (G) a[6], (H) a[7], (I) a[8]));
    }

    @SuppressWarnings("unchecked")
    static <A, B, C, D, E, F, G, H, I, J, R> YamlCodec<R> record(
            Field<A> f1, Field<B> f2, Field<C> f3, Field<D> f4, Field<E> f5, Field<F> f6,
            Field<G> f7, Field<H> f8, Field<I> f9, Field<J> f10,
            Fn10<A, B, C, D, E, F, G, H, I, J, R> ctor
    ) {
        Objects.requireNonNull(ctor, "ctor");
        return YamlCodecOps.recordCodec(List.of(f1, f2, f3, f4, f5, f6, f7, f8, f9, f10),
                a -> ctor.apply((A) a[0], (B) a[1], (C) a[2], (D) a[3], (E) a[4], (F) a[5], (G) a[6], (H) a[7], (I) a[8], (J) a[9]));
    }
}

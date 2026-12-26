package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Pure Java pre-compiled text template supporting literal segments, {@code {key:-default}}
 * context parameters, and {@code %ns_params:-default%} placeholder tokens with attachment slots
 * so downstream modules can cache engine-native compiled forms directly on each node.
 */
@ThreadSafe
public final class CompiledText {

    private static final CompiledText EMPTY = new CompiledText("", new Part[0], false, 0);

    sealed interface Part permits LiteralPart, ParamPart, PlaceholderPart {}

    record LiteralPart(String text) implements Part {}

    static final class ParamPart implements Part {
        private record SchemaCache(ContextSchema schema, ContextSchema.@Nullable NamespaceBinding binding) {}

        final String key;
        final @Nullable String defaultValue;
        final @Nullable String namespace;
        final @Nullable String qualifier;
        final @Nullable String suffix;
        final boolean isVar;
        private volatile @Nullable SchemaCache schemaCache;

        ParamPart(
                String key,
                @Nullable String defaultValue,
                @Nullable String namespace,
                @Nullable String qualifier,
                @Nullable String suffix
        ) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.namespace = namespace;
            this.qualifier = qualifier;
            this.suffix = suffix;
            this.isVar = "var".equals(namespace);
        }

        ContextSchema.@Nullable NamespaceBinding resolveBinding(ContextSchema schema) {
            SchemaCache cached = this.schemaCache;
            if (cached != null && cached.schema == schema) {
                return cached.binding;
            }
            ContextSchema.NamespaceBinding binding = namespace != null ? schema.binding(namespace) : null;
            this.schemaCache = new SchemaCache(schema, binding);
            return binding;
        }
    }

    record PlaceholderPart(PlaceholderToken token) implements Part {}

    /** Single parsed {@code %...%} token carrying a lazily populated module attachment slot. */
    @ThreadSafe
    public static final class PlaceholderToken {
        private final String rawToken;
        private final @Nullable String defaultValue;
        private volatile @Nullable Object attachment;

        PlaceholderToken(String rawToken, @Nullable String defaultValue) {
            this.rawToken = rawToken;
            this.defaultValue = defaultValue;
        }

        public String rawToken() { return rawToken; }
        public @Nullable String defaultValue() { return defaultValue; }
        public String fallback() { return defaultValue != null ? defaultValue : rawToken; }

        @SuppressWarnings("unchecked")
        public <R> R cachedAttachment(Function<String, R> compiler) {
            Object existing = this.attachment;
            if (existing != null) {
                return (R) existing;
            }
            R built = Objects.requireNonNull(compiler.apply(rawToken), "compiler returned null");
            this.attachment = built;
            return built;
        }
    }

    private final String raw;
    private final Part[] parts;
    private final @Nullable ParamPart singleParam;
    private final boolean hasParams;
    private final int placeholderCount;
    private volatile @Nullable Object attachment;

    private CompiledText(String raw, Part[] parts, boolean hasParams, int placeholderCount) {
        this.raw = raw;
        this.parts = parts;
        this.singleParam = parts.length == 1 && parts[0] instanceof ParamPart p ? p : null;
        this.hasParams = hasParams;
        this.placeholderCount = placeholderCount;
    }

    public static CompiledText empty() {
        return EMPTY;
    }

    public static CompiledText compile(String raw) {
        Objects.requireNonNull(raw, "raw");
        if (raw.isEmpty()) {
            return EMPTY;
        }
        List<Part> list = new ArrayList<>(4);
        StringBuilder literal = new StringBuilder();
        boolean foundParams = false;
        int foundPlaceholders = 0;
        int i = 0;
        int len = raw.length();
        while (i < len) {
            char c = raw.charAt(i);
            if (c == '{') {
                int close = raw.indexOf('}', i + 1);
                if (close > i + 1) {
                    flushLiteral(literal, list);
                    list.add(parseParam(raw.substring(i + 1, close)));
                    foundParams = true;
                    i = close + 1;
                    continue;
                }
            } else if (c == '%') {
                int close = findPlaceholderClose(raw, i + 1);
                if (close > i + 1) {
                    flushLiteral(literal, list);
                    list.add(new PlaceholderPart(parsePlaceholder(raw.substring(i, close + 1))));
                    foundPlaceholders++;
                    i = close + 1;
                    continue;
                }
            }
            literal.append(c);
            i++;
        }
        flushLiteral(literal, list);
        return new CompiledText(raw, list.toArray(Part[]::new), foundParams, foundPlaceholders);
    }

    /**
     * Rewrites {@code %...%} placeholder tokens inside {@code expr} into synthetic formula
     * variable names while leaving arithmetic modulo operators untouched.
     */
    public static String extractFormulaPlaceholders(
            String expr, List<String> varNames, List<PlaceholderToken> outTokens
    ) {
        if (expr.indexOf('%') < 0) {
            return expr;
        }
        StringBuilder out = new StringBuilder(expr.length());
        int i = 0;
        int len = expr.length();
        while (i < len) {
            if (expr.charAt(i) == '%') {
                int close = findPlaceholderClose(expr, i + 1);
                if (close > i + 1) {
                    String rawTok = expr.substring(i, close + 1);
                    String varName = "__p" + varNames.size();
                    varNames.add(varName);
                    outTokens.add(parsePlaceholder(rawTok));
                    out.append(varName);
                    i = close + 1;
                    continue;
                }
            }
            out.append(expr.charAt(i++));
        }
        return out.toString();
    }

    public String raw() { return raw; }
    public boolean isStatic() { return !hasParams && placeholderCount == 0; }
    public boolean hasParams() { return hasParams; }
    public int placeholderCount() { return placeholderCount; }

    public String evaluate(ExecutionContext ctx) {
        if (singleParam != null) return evaluateParam(singleParam, ctx);
        if (isStatic()) {
            return raw;
        }
        if (parts.length == 1) {
            return evalPart(parts[0], ctx);
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < parts.length; i++) {
            out.append(evalPart(parts[i], ctx));
        }
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    public <R> R cachedAttachment(Function<String, R> compiler) {
        Object existing = this.attachment;
        if (existing != null) {
            return (R) existing;
        }
        R built = Objects.requireNonNull(compiler.apply(raw), "compiler returned null");
        this.attachment = built;
        return built;
    }

    private static String evalPart(Part part, ExecutionContext ctx) {
        return switch (part) {
            case LiteralPart lit -> lit.text();
            case ParamPart param -> evaluateParam(param, ctx);
            case PlaceholderPart ph -> ctx.resolvePlaceholder(ph.token());
        };
    }

    private static String evaluateParam(ParamPart param, ExecutionContext ctx) {
        String value = ctx.resolveParam(param);
        if (value != null) return value;
        if (param.defaultValue != null) return param.defaultValue;
        return param.namespace != null ? "" : "{" + param.key + "}";
    }

    private static void flushLiteral(StringBuilder buf, List<Part> out) {
        if (!buf.isEmpty()) {
            out.add(new LiteralPart(buf.toString()));
            buf.setLength(0);
        }
    }

    private static ParamPart parseParam(String body) {
        int defIdx = body.indexOf(":-");
        String key = (defIdx > 0 ? body.substring(0, defIdx) : body).strip();
        String defaultValue = defIdx > 0 ? body.substring(defIdx + 2) : null;
        int dot = key.indexOf('.');
        if (dot > 0 && dot < key.length() - 1) {
            String head = key.substring(0, dot);
            String suffix = key.substring(dot + 1);
            int at = head.indexOf('@');
            String ns = at > 0 ? head.substring(0, at) : head;
            String qualifier = (at > 0 && at + 1 < head.length()) ? head.substring(at + 1) : null;
            return new ParamPart(key, defaultValue, ns, qualifier, suffix);
        }
        return new ParamPart(key, defaultValue, null, null, null);
    }

    private static PlaceholderToken parsePlaceholder(String rawToken) {
        String inner = rawToken.substring(1, rawToken.length() - 1);
        int defIdx = inner.indexOf(":-");
        String defaultValue = defIdx > 0 ? inner.substring(defIdx + 2) : null;
        return new PlaceholderToken(rawToken, defaultValue);
    }

    static int findPlaceholderClose(String input, int from) {
        int len = input.length();
        if (from >= len || !isIdentStart(input.charAt(from))) {
            return -1;
        }
        boolean hasUnderscore = false;
        for (int i = from; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%') {
                return hasUnderscore ? i : -1;
            }
            if (c == '_') {
                hasUnderscore = true;
            } else if (c <= ' ' || c == '<' || c == '>') {
                return -1;
            }
        }
        return -1;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        return obj instanceof CompiledText other && raw.equals(other.raw);
    }

    @Override
    public int hashCode() {
        return raw.hashCode();
    }

    @Override
    public String toString() {
        return raw;
    }
}

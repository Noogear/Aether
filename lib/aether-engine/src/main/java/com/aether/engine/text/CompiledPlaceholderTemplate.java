package com.aether.engine.text;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Zero-regex, pre-compiled placeholder template with generation-stamped Handle Pinning,
 * pre-deserialization value snapshots for diffing, and automatic {@link PlaceholderEvalScope}
 * deduplication. Supports {@code %ns_params%}, {@code %rel_ns_params%}, {@code %owner:ns_params%},
 * {@code %viewer:ns_params%}, and {@code %...:-default%}.
 */
@ThreadSafe
public final class CompiledPlaceholderTemplate {

    private static final String[] EMPTY_VALUES = new String[0];

    public enum Scope { PRIMARY, OWNER, VIEWER, RELATIONAL }

    /** Compiled single placeholder token with lock-free generation-stamped Handle Pinning. */
    @ThreadSafe
    public static final class CompiledToken {

        private record Pin(PlaceholderService service, long generation, @Nullable Object handle) {}

        private final Scope scope;
        private final String namespace;
        private final String params;
        private final @Nullable String defaultValue;
        private final String rawToken;
        private final boolean requiresViewer;
        private volatile @Nullable Pin pin;

        CompiledToken(Scope scope, String namespace, String params, @Nullable String defaultValue, String rawToken) {
            this.scope = scope;
            this.namespace = namespace;
            this.params = params;
            this.defaultValue = defaultValue;
            this.rawToken = rawToken;
            this.requiresViewer = scope == Scope.VIEWER || scope == Scope.RELATIONAL;
        }

        public Scope scope() { return scope; }
        public String namespace() { return namespace; }
        public String params() { return params; }
        public @Nullable String defaultValue() { return defaultValue; }
        public String rawToken() { return rawToken; }
        public boolean requiresViewer() { return requiresViewer; }
        public String fallback() { return defaultValue != null ? defaultValue : rawToken; }

        /** Evaluates this token returning raw {@code @Nullable String} without applying fallback. */
        @HotPath
        public @Nullable String evaluate(
                PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer
        ) {
            boolean relational = scope == Scope.RELATIONAL;
            if (relational && (!(primary instanceof Player) || viewer == null)) return null;
            OfflinePlayer subject = scope == Scope.VIEWER ? (viewer != null ? viewer : primary) : primary;
            PlaceholderEvalScope evalScope = PlaceholderEvalScope.current();
            if (evalScope != null) {
                return evalScope.resolve(service, relational, subject, relational ? viewer : null, namespace, params,
                        () -> evaluatePinned(service, relational, subject, viewer));
            }
            return evaluatePinned(service, relational, subject, viewer);
        }

        /** Resolves this token applying {@link #fallback()} if the underlying placeholder returns {@code null}. */
        @HotPath
        public String resolve(PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
            String value = evaluate(service, primary, viewer);
            return value != null ? value : fallback();
        }

        /** Resolves this token to a finite double for {@link com.aether.core.math.FormulaEngine}. */
        public double resolveNumber(
                PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer
        ) {
            String value = evaluate(service, primary, viewer);
            if (value == null) value = defaultValue;
            if (value == null || value.isBlank()) return 0.0D;
            try {
                double parsed = Double.parseDouble(value.trim());
                return Double.isFinite(parsed) ? parsed : 0.0D;
            } catch (NumberFormatException ignored) { return 0.0D; }
        }

        @HotPath
        private @Nullable String evaluatePinned(
                PlaceholderService service, boolean relational, @Nullable OfflinePlayer subject, @Nullable Player viewer
        ) {
            long gen = service.generation();
            Pin current = this.pin;
            if (current == null || current.service() != service || current.generation() != gen) {
                current = new Pin(service, gen, service.lookupPinHandle(namespace, params, relational));
                this.pin = current;
            }
            Object handle = current.handle();
            return handle == null ? null : service.invokePinned(handle, relational, subject, viewer, namespace, params);
        }

        boolean sameKey(CompiledToken other) {
            return scope == other.scope && namespace.equals(other.namespace) && params.equals(other.params);
        }
    }

    /** Rewritten mathematical formula expression + ordered pinned placeholder slots. */
    public record FormulaBinding(String rewrittenExpression, List<String> variableNames, List<CompiledToken> tokens) {
        public FormulaBinding {
            Objects.requireNonNull(rewrittenExpression, "rewrittenExpression");
            variableNames = List.copyOf(Objects.requireNonNull(variableNames, "variableNames"));
            tokens = List.copyOf(Objects.requireNonNull(tokens, "tokens"));
        }

        public double[] evaluateSlots(PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
            double[] values = new double[tokens.size()];
            for (int i = 0; i < values.length; i++) values[i] = tokens.get(i).resolveNumber(service, primary, viewer);
            return values;
        }
    }

    private final String raw;
    private final String[] literals;
    private final CompiledToken[] tokens;
    private final boolean requiresViewer;
    private final boolean hasDuplicateTokens;

    private CompiledPlaceholderTemplate(String raw, String[] literals, CompiledToken[] tokens) {
        this.raw = raw;
        this.literals = literals;
        this.tokens = tokens;
        boolean viewerDep = false, dup = false;
        for (int i = 0; i < tokens.length; i++) {
            if (tokens[i].requiresViewer()) viewerDep = true;
            for (int j = i + 1; !dup && j < tokens.length; j++) {
                if (tokens[i].sameKey(tokens[j])) dup = true;
            }
        }
        this.requiresViewer = viewerDep;
        this.hasDuplicateTokens = dup;
    }

    public String raw() { return raw; }
    public boolean isStatic() { return tokens.length == 0; }
    public boolean hasTokens() { return tokens.length > 0; }
    public int tokenCount() { return tokens.length; }
    public boolean requiresViewer() { return requiresViewer; }
    public CompiledToken token(int index) { return tokens[index]; }
    public List<CompiledToken> tokens() { return List.of(tokens); }
    String[] literals() { return literals; }

    /** Evaluates all token slots into a pre-deserialization snapshot suitable for diff-skipping. */
    @HotPath
    public String[] evaluateTokenValues(
            PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer
    ) {
        if (tokens.length == 0) return EMPTY_VALUES;
        if (hasDuplicateTokens && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> evalArray(service, primary, viewer));
        }
        return evalArray(service, primary, viewer);
    }

    /** Renders plain text directly from a pre-evaluated token snapshot. */
    @HotPath
    public String renderFromValues(@Nullable String[] values) {
        if (tokens.length == 0) return raw;
        Objects.requireNonNull(values, "values");
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < tokens.length; i++) {
            sb.append(literals[i]).append(values[i] != null ? values[i] : tokens[i].fallback());
        }
        return sb.append(literals[tokens.length]).toString();
    }

    /** Renders the template; returns {@link #raw()} directly with zero allocation when static. */
    @HotPath
    public String render(PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
        if (tokens.length == 0) return raw;
        if (hasDuplicateTokens && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> renderDirect(service, primary, viewer));
        }
        return renderDirect(service, primary, viewer);
    }

    public static boolean valuesEqual(@Nullable String[] a, @Nullable String[] b) { return Arrays.equals(a, b); }

    /** Compiles a text template in a single O(N) pass with zero regex allocations. */
    public static CompiledPlaceholderTemplate compile(String raw) {
        Objects.requireNonNull(raw, "raw");
        if (raw.indexOf('%') < 0) return new CompiledPlaceholderTemplate(raw, new String[]{raw}, new CompiledToken[0]);
        List<String> lits = new ArrayList<>(4);
        List<CompiledToken> toks = new ArrayList<>(4);
        int len = raw.length(), cursor = 0, i = 0;
        while (i < len) {
            int open = raw.indexOf('%', i);
            if (open < 0 || open + 2 >= len) break;
            int close = findClosingPercent(raw, open + 1, len);
            if (close < 0) { i = open + 1; continue; }
            CompiledToken parsed = parseToken(raw.substring(open + 1, close), raw.substring(open, close + 1));
            if (parsed == null) { i = open + 1; continue; }
            lits.add(raw.substring(cursor, open));
            toks.add(parsed);
            cursor = close + 1;
            i = cursor;
        }
        if (toks.isEmpty()) return new CompiledPlaceholderTemplate(raw, new String[]{raw}, new CompiledToken[0]);
        lits.add(raw.substring(cursor));
        return new CompiledPlaceholderTemplate(raw, lits.toArray(String[]::new), toks.toArray(CompiledToken[]::new));
    }

    /** Rewrites embedded placeholder tokens inside a math expression without clashing with {@code a % b}. */
    public static FormulaBinding compileForFormula(String expression) {
        Objects.requireNonNull(expression, "expression");
        if (expression.indexOf('%') < 0) return new FormulaBinding(expression, List.of(), List.of());
        StringBuilder rewritten = new StringBuilder(expression.length());
        List<String> names = new ArrayList<>(4);
        List<CompiledToken> toks = new ArrayList<>(4);
        int len = expression.length(), cursor = 0, i = 0;
        while (i < len) {
            int open = expression.indexOf('%', i);
            if (open < 0 || open + 2 >= len) break;
            int close = findClosingPercent(expression, open + 1, len);
            if (close < 0) { i = open + 1; continue; }
            CompiledToken parsed = parseToken(expression.substring(open + 1, close), expression.substring(open, close + 1));
            if (parsed == null) { i = open + 1; continue; }
            rewritten.append(expression, cursor, open);
            String varName = "__p" + toks.size();
            rewritten.append(varName);
            names.add(varName);
            toks.add(parsed);
            cursor = close + 1;
            i = cursor;
        }
        return new FormulaBinding(rewritten.append(expression, cursor, len).toString(), names, toks);
    }

    static @Nullable CompiledToken parseToken(String body, String rawToken) {
        if (body.isEmpty() || !isIdentStart(body.charAt(0))) return null;
        String defaultValue = null;
        int defIdx = body.indexOf(":-");
        String core = defIdx > 0 ? body.substring(0, defIdx) : body;
        if (defIdx > 0) defaultValue = body.substring(defIdx + 2);
        Scope scope = Scope.PRIMARY;
        if (core.startsWith("owner:")) { scope = Scope.OWNER; core = core.substring(6); }
        else if (core.startsWith("viewer:")) { scope = Scope.VIEWER; core = core.substring(7); }
        else if (core.startsWith("rel_")) { scope = Scope.RELATIONAL; core = core.substring(4); }
        int sep = core.indexOf('_');
        if (sep <= 0 || sep >= core.length() - 1) return null;
        String namespace = core.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!isValidNamespace(namespace)) return null;
        return new CompiledToken(scope, namespace, core.substring(sep + 1), defaultValue, rawToken);
    }

    private String[] evalArray(PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
        String[] out = new String[tokens.length];
        for (int i = 0; i < tokens.length; i++) out[i] = tokens[i].resolve(service, primary, viewer);
        return out;
    }

    private String renderDirect(PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < tokens.length; i++) sb.append(literals[i]).append(tokens[i].resolve(service, primary, viewer));
        return sb.append(literals[tokens.length]).toString();
    }

    private static int findClosingPercent(String s, int from, int len) {
        for (int j = from; j < len; j++) {
            char c = s.charAt(j);
            if (c == '%') return j;
            if (c <= ' ' || c == '\n' || c == '\r' || c == '<' || c == '>') return -1;
        }
        return -1;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static boolean isValidNamespace(String ns) {
        for (int i = 0; i < ns.length(); i++) {
            char c = ns.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) return false;
        }
        return true;
    }
}

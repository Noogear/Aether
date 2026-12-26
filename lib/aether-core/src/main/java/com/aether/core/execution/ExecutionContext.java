package com.aether.core.execution;

import com.aether.core.execution.CompiledText.PlaceholderToken;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Stack-friendly execution context backed by a compact {@code Object[]} slot array with lazy
 * local variable allocation, parent read-through fallback, and cancellation propagation.
 */
public final class ExecutionContext {

    private static final Object[] EMPTY_SLOTS = new Object[0];

    /** Fallback parameter resolver consulted when a key is not backed by a schema slot. */
    @FunctionalInterface
    public interface ParamResolver {
        @Nullable String resolve(String key);
    }

    /** External placeholder resolver backing {@code %ns_params%} tokens inside pure Java scripts. */
    @FunctionalInterface
    public interface PlaceholderResolver {
        @Nullable String resolve(PlaceholderToken token);

        default double resolveNumberOrNaN(PlaceholderToken token) {
            String raw = resolve(token);
            if (raw == null) raw = token.defaultValue();
            if (raw == null || raw.isBlank()) return Double.NaN;
            Double parsed = ConditionExpr.parseFiniteDouble(raw.strip());
            return parsed != null ? parsed : Double.NaN;
        }
    }

    private final ContextSchema schema;
    private final Object[] slots;
    private final @Nullable ExecutionContext parent;
    private boolean cancelled;
    private @Nullable Map<String, Object> vars;
    private @Nullable ParamResolver fallbackParams;
    private @Nullable PlaceholderResolver placeholderResolver;
    private @Nullable Predicate<String> permissionChecker;

    private ExecutionContext(ContextSchema schema, @Nullable ExecutionContext parent) {
        this.schema = schema;
        int count = schema.slotCount();
        this.slots = count == 0 ? EMPTY_SLOTS : new Object[count];
        this.parent = parent;
    }

    public static ExecutionContext create() {
        return new ExecutionContext(ContextSchema.EMPTY, null);
    }

    public static ExecutionContext create(ContextSchema schema) {
        return new ExecutionContext(Objects.requireNonNull(schema, "schema"), null);
    }

    public ExecutionContext child() {
        return new ExecutionContext(schema, this);
    }

    @SuppressWarnings("unchecked")
    public <T> @Nullable T get(ContextKey<T> key) {
        Objects.requireNonNull(key, "key");
        if (key.slot >= slots.length) {
            throw new IllegalArgumentException("ContextKey does not belong to schema: " + key.id);
        }
        return (T) readSlot(key.slot);
    }

    public <T> T require(ContextKey<T> key) {
        T found = get(key);
        if (found == null) throw new NoSuchElementException("Missing ExecutionContext key: " + key.id);
        return found;
    }

    public <T> void set(ContextKey<T> key, @Nullable T value) {
        Objects.requireNonNull(key, "key");
        if (key.slot >= slots.length) {
            throw new IllegalArgumentException("ContextKey does not belong to schema: " + key.id);
        }
        slots[key.slot] = value;
    }

    public ExecutionContext withFallbackParams(@Nullable ParamResolver resolver) {
        this.fallbackParams = resolver;
        return this;
    }

    public ExecutionContext withPlaceholders(@Nullable PlaceholderResolver resolver) {
        this.placeholderResolver = resolver;
        return this;
    }

    public ExecutionContext withPermissions(@Nullable Predicate<String> checker) {
        this.permissionChecker = checker;
        return this;
    }

    public boolean isCancelled() {
        for (ExecutionContext cur = this; cur != null; cur = cur.parent) {
            if (cur.cancelled) return true;
        }
        return false;
    }

    public void cancel() {
        this.cancelled = true;
    }

    public boolean hasLocalVars() {
        return vars != null && !vars.isEmpty();
    }

    public @Nullable Object getVar(String key) {
        Objects.requireNonNull(key, "key");
        return getVarTrusted(key);
    }

    private @Nullable Object getVarTrusted(String key) {
        for (ExecutionContext cur = this; cur != null; cur = cur.parent) {
            Map<String, Object> local = cur.vars;
            if (local != null && local.containsKey(key)) return local.get(key);
        }
        return null;
    }

    public @Nullable String getVarString(String key) {
        Object val = getVar(key);
        return val != null ? val.toString() : null;
    }

    public void setVar(String key, @Nullable Object value) {
        Objects.requireNonNull(key, "key");
        if (vars == null) vars = new LinkedHashMap<>(4);
        vars.put(key, value);
    }

    public @Nullable String resolveParam(String key) {
        Objects.requireNonNull(key, "key");
        int dot = key.indexOf('.');
        String qualifier = null;
        String suffix = null;
        boolean isVar = false;
        ContextSchema.NamespaceBinding binding = null;
        if (dot > 0 && dot < key.length() - 1) {
            String head = key.substring(0, dot);
            suffix = key.substring(dot + 1);
            int at = head.indexOf('@');
            String ns = at > 0 ? head.substring(0, at) : head;
            qualifier = (at > 0 && at + 1 < head.length()) ? head.substring(at + 1) : null;
            isVar = "var".equals(ns);
            binding = schema.binding(ns);
        }
        return walkResolveParam(key, isVar, binding, suffix, qualifier);
    }

    @Nullable String resolveParam(CompiledText.ParamPart param) {
        ContextSchema.NamespaceBinding binding = param.namespace != null && param.suffix != null
                ? param.resolveBinding(schema)
                : null;
        if (parent == null && fallbackParams == null && !param.isVar && binding != null) {
            return resolveBinding(binding, param.suffix, param.qualifier);
        }
        return walkResolveParam(param.key, param.isVar, binding, param.suffix, param.qualifier);
    }

    private @Nullable String walkResolveParam(
            String key,
            boolean isVar,
            ContextSchema.@Nullable NamespaceBinding binding,
            @Nullable String suffix,
            @Nullable String qualifier
    ) {
        for (ExecutionContext cur = this; cur != null; cur = cur.parent) {
            if (suffix != null) {
                String resolved = cur.resolvePreparedParam(isVar, binding, suffix, qualifier);
                if (resolved != null) return resolved;
            }
            if (cur.fallbackParams != null) {
                String resolved = cur.fallbackParams.resolve(key);
                if (resolved != null) return resolved;
            }
        }
        return null;
    }

    private @Nullable String resolvePreparedParam(
            boolean isVar,
            ContextSchema.@Nullable NamespaceBinding binding,
            String suffix,
            @Nullable String qualifier
    ) {
        if (isVar) {
            Object local = getVarTrusted(suffix);
            if (local != null) return local.toString();
        }
        return binding != null ? resolveBinding(binding, suffix, qualifier) : null;
    }

    public String resolvePlaceholder(PlaceholderToken token) {
        PlaceholderResolver resolver = activePlaceholders();
        if (resolver != null) {
            String value = resolver.resolve(token);
            if (value != null) return value;
        }
        return token.fallback();
    }

    public double resolvePlaceholderNumberOrNaN(PlaceholderToken token) {
        PlaceholderResolver resolver = activePlaceholders();
        if (resolver != null) return resolver.resolveNumberOrNaN(token);
        String def = token.defaultValue();
        if (def == null || def.isBlank()) return Double.NaN;
        Double parsed = ConditionExpr.parseFiniteDouble(def.strip());
        return parsed != null ? parsed : Double.NaN;
    }

    public boolean hasPermission(String node) {
        String trimmed = node.strip();
        if (trimmed.isEmpty()) return false;
        Predicate<String> checker = activePermissions();
        return checker != null && checker.test(trimmed);
    }

    public String eval(CompiledText text) {
        return text.evaluate(this);
    }

    private @Nullable Object readSlot(int idx) {
        for (ExecutionContext cur = this; cur != null; cur = cur.parent) {
            Object local = cur.slots[idx];
            if (local != null) return local;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private @Nullable String resolveBinding(
            ContextSchema.NamespaceBinding binding, String suffix, @Nullable String qualifier
    ) {
        ChainResolver<Object> resolver = (ChainResolver<Object>) binding.resolver();
        Object target = readSlot(binding.slot());
        return target != null ? resolver.resolve(target, suffix, qualifier) : null;
    }

    private @Nullable PlaceholderResolver activePlaceholders() {
        for (ExecutionContext cur = this; cur != null; cur = cur.parent) {
            if (cur.placeholderResolver != null) return cur.placeholderResolver;
        }
        return null;
    }

    private @Nullable Predicate<String> activePermissions() {
        for (ExecutionContext cur = this; cur != null; cur = cur.parent) {
            if (cur.permissionChecker != null) return cur.permissionChecker;
        }
        return null;
    }
}

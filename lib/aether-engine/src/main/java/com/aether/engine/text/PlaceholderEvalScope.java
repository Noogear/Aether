package com.aether.engine.text;

import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Re-entrant, Java 25 {@link ScopedValue}-bound per-frame placeholder deduplication scope
 * backed by an inline single-entry MRU slot and lazy {@link HashMap} promotion.
 * <p>
 * Guarantees identical placeholders queried repeatedly within a single GUI render, multi-line
 * lore, or paginated frame execute at most once — while automatically bypassing stale entries
 * if {@link PlaceholderService#mutationEpoch()} advances mid-frame and discarding the entire
 * frame on scope exit (zero cross-frame staleness).
 */
public final class PlaceholderEvalScope {

    private static final int MAX_ENTRIES = 4_096;
    private static final Object NULL_SENTINEL = new Object();
    private static final PlaceholderEvalScope UNBOUND = new PlaceholderEvalScope();
    private static final ScopedValue<PlaceholderEvalScope> ACTIVE = ScopedValue.newInstance();

    private record EvalKey(
            PlaceholderService service,
            long mutationEpoch,
            boolean relational,
            @Nullable UUID firstId,
            @Nullable UUID secondId,
            String namespace,
            String params
    ) {}

    private @Nullable PlaceholderService lastService;
    private long lastEpoch;
    private boolean lastRelational;
    private @Nullable UUID lastFirstId;
    private @Nullable UUID lastSecondId;
    private @Nullable String lastNamespace;
    private @Nullable String lastParams;
    private @Nullable String lastValue;
    private @Nullable Map<EvalKey, Object> cache;

    private PlaceholderEvalScope() {}

    /** Executes {@code action} inside a deduplicated evaluation frame (re-uses outer frame if nested). */
    public static void run(Runnable action) {
        Objects.requireNonNull(action, "action");
        if (ACTIVE.isBound()) action.run();
        else ScopedValue.where(ACTIVE, new PlaceholderEvalScope()).run(action);
    }

    /** Executes {@code supplier} inside a deduplicated evaluation frame (re-uses outer frame if nested). */
    public static <T> T call(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        if (ACTIVE.isBound()) return supplier.get();
        return ScopedValue.where(ACTIVE, new PlaceholderEvalScope()).call(supplier::get);
    }

    public static boolean isActive() { return ACTIVE.isBound(); }

    static @Nullable PlaceholderEvalScope current() {
        var frame = ACTIVE.orElse(UNBOUND);
        return frame == UNBOUND ? null : frame;
    }

    @Nullable String resolveSingleToken(
            CompiledPlaceholderTemplate.CompiledToken token,
            PlaceholderService service,
            @Nullable OfflinePlayer subject
    ) {
        long epoch = service.mutationEpoch();
        UUID firstId = subject != null ? subject.getUniqueId() : null;
        String ns = token.namespace();
        String params = token.params();
        if (matchesLast(service, epoch, false, firstId, null, ns, params)) {
            return lastValue;
        }
        EvalKey key = null;
        if (cache != null) {
            key = new EvalKey(service, epoch, false, firstId, null, ns, params);
            Object hit = cache.get(key);
            if (hit != null) {
                return recordMapHit(service, epoch, false, firstId, null, ns, params, hit);
            }
        }
        String resolved = token.evaluateSinglePinned(service, subject);
        if (service.mutationEpoch() == epoch) {
            storeResult(key, service, epoch, false, firstId, null, ns, params, resolved);
        }
        return resolved;
    }

    @Nullable String resolveRelationalToken(
            CompiledPlaceholderTemplate.CompiledToken token,
            PlaceholderService service,
            Player first,
            Player second
    ) {
        long epoch = service.mutationEpoch();
        UUID firstId = first.getUniqueId();
        UUID secondId = second.getUniqueId();
        String ns = token.namespace();
        String params = token.params();
        if (matchesLast(service, epoch, true, firstId, secondId, ns, params)) {
            return lastValue;
        }
        EvalKey key = null;
        if (cache != null) {
            key = new EvalKey(service, epoch, true, firstId, secondId, ns, params);
            Object hit = cache.get(key);
            if (hit != null) {
                return recordMapHit(service, epoch, true, firstId, secondId, ns, params, hit);
            }
        }
        String resolved = token.evaluateRelationalPinned(service, first, second);
        if (service.mutationEpoch() == epoch) {
            storeResult(key, service, epoch, true, firstId, secondId, ns, params, resolved);
        }
        return resolved;
    }

    @Nullable String resolve(
            PlaceholderService service,
            boolean relational,
            @Nullable OfflinePlayer first,
            @Nullable Player second,
            String namespace,
            String params,
            Supplier<@Nullable String> evaluator
    ) {
        long epoch = service.mutationEpoch();
        UUID firstId = first != null ? first.getUniqueId() : null;
        UUID secondId = second != null ? second.getUniqueId() : null;
        if (matchesLast(service, epoch, relational, firstId, secondId, namespace, params)) {
            return lastValue;
        }
        EvalKey key = null;
        if (cache != null) {
            key = new EvalKey(service, epoch, relational, firstId, secondId, namespace, params);
            Object hit = cache.get(key);
            if (hit != null) {
                return recordMapHit(service, epoch, relational, firstId, secondId, namespace, params, hit);
            }
        }
        String resolved = evaluator.get();
        if (service.mutationEpoch() == epoch) {
            storeResult(key, service, epoch, relational, firstId, secondId, namespace, params, resolved);
        }
        return resolved;
    }

    private boolean matchesLast(
            PlaceholderService service, long epoch, boolean relational,
            @Nullable UUID firstId, @Nullable UUID secondId, String namespace, String params
    ) {
        return lastService == service
                && lastEpoch == epoch
                && lastRelational == relational
                && Objects.equals(lastFirstId, firstId)
                && Objects.equals(lastSecondId, secondId)
                && Objects.equals(lastNamespace, namespace)
                && Objects.equals(lastParams, params);
    }

    private @Nullable String recordMapHit(
            PlaceholderService service, long epoch, boolean relational,
            @Nullable UUID firstId, @Nullable UUID secondId, String namespace, String params, Object hit
    ) {
        String val = hit == NULL_SENTINEL ? null : (String) hit;
        recordLast(service, epoch, relational, firstId, secondId, namespace, params, val);
        return val;
    }

    private void storeResult(
            @Nullable EvalKey key, PlaceholderService service, long epoch, boolean relational,
            @Nullable UUID firstId, @Nullable UUID secondId, String namespace, String params, @Nullable String resolved
    ) {
        if (lastService == null) {
            recordLast(service, epoch, relational, firstId, secondId, namespace, params, resolved);
            return;
        }
        Map<EvalKey, Object> map = ensureMapPromoted();
        if (map.size() < MAX_ENTRIES) {
            EvalKey targetKey = key != null ? key : new EvalKey(service, epoch, relational, firstId, secondId, namespace, params);
            map.put(targetKey, resolved != null ? resolved : NULL_SENTINEL);
        }
        recordLast(service, epoch, relational, firstId, secondId, namespace, params, resolved);
    }

    private Map<EvalKey, Object> ensureMapPromoted() {
        Map<EvalKey, Object> map = cache;
        if (map == null) {
            map = new HashMap<>(8);
            cache = map;
            if (lastService != null) {
                EvalKey prev = new EvalKey(
                        lastService, lastEpoch, lastRelational, lastFirstId, lastSecondId,
                        Objects.requireNonNull(lastNamespace), Objects.requireNonNull(lastParams)
                );
                map.put(prev, lastValue != null ? lastValue : NULL_SENTINEL);
            }
        }
        return map;
    }

    private void recordLast(
            PlaceholderService service, long epoch, boolean relational,
            @Nullable UUID firstId, @Nullable UUID secondId, String namespace, String params, @Nullable String value
    ) {
        this.lastService = service;
        this.lastEpoch = epoch;
        this.lastRelational = relational;
        this.lastFirstId = firstId;
        this.lastSecondId = secondId;
        this.lastNamespace = namespace;
        this.lastParams = params;
        this.lastValue = value;
    }
}

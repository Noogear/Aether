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
 * backed by a standard {@link HashMap}.
 * <p>
 * Guarantees identical placeholders queried repeatedly within a single GUI render, multi-line
 * lore, or paginated frame execute at most once — while automatically bypassing stale entries
 * if {@link PlaceholderService#mutationEpoch()} advances mid-frame and discarding the entire
 * frame on scope exit (zero cross-frame staleness).
 */
public final class PlaceholderEvalScope {

    private static final int MAX_ENTRIES = 4_096;
    private static final String NULL_SENTINEL = new String("\u0000NULL");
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

    private @Nullable Map<EvalKey, String> cache;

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
        return ACTIVE.isBound() ? ACTIVE.get() : null;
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
        EvalKey key = new EvalKey(
                service, epoch, relational,
                first != null ? first.getUniqueId() : null,
                second != null ? second.getUniqueId() : null,
                namespace, params
        );
        Map<EvalKey, String> map = cache;
        if (map == null) {
            cache = map = new HashMap<>(8);
        } else {
            String hit = map.get(key);
            if (hit != null) return hit == NULL_SENTINEL ? null : hit;
        }
        String resolved = evaluator.get();
        if (service.mutationEpoch() == epoch && map.size() < MAX_ENTRIES) {
            map.put(key, resolved != null ? resolved : NULL_SENTINEL);
        }
        return resolved;
    }
}

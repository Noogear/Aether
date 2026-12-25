package com.aether.gameplay.permission;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Declarative numeric permission/quota limit policy resolved by {@link PermissionService}.
 * <p>
 * Evaluation precedence:
 * <ol>
 *   <li>{@link #bypassPermission()} &rarr; {@link Integer#MAX_VALUE}</li>
 *   <li>O(1) LuckPerms meta key ({@link #metaKey()}) supporting integer values or {@code unlimited}/{@code *}/{@code -1}</li>
 *   <li>Highest matching entry in {@link #explicitTiers()}</li>
 *   <li>Highest numeric suffix under {@link #permissionPrefix()} (e.g. {@code aether.homes.10}, or {@code *}/{@code unlimited}/{@code -1})</li>
 *   <li>{@link #defaultLimit()}</li>
 * </ol>
 */
public record NumericLimitPolicy(
        String metaKey,
        String permissionPrefix,
        @Nullable String bypassPermission,
        Map<String, Integer> explicitTiers,
        int defaultLimit
) {
    private static final Logger LOGGER = LoggerFactory.getLogger(NumericLimitPolicy.class);

    public NumericLimitPolicy {
        metaKey = Objects.requireNonNull(metaKey, "metaKey").strip();
        permissionPrefix = Objects.requireNonNull(permissionPrefix, "permissionPrefix").strip().toLowerCase(Locale.ROOT);
        bypassPermission = (bypassPermission == null || bypassPermission.isBlank()) ? null : bypassPermission.strip();
        explicitTiers = Map.copyOf(Objects.requireNonNull(explicitTiers, "explicitTiers"));
        if (defaultLimit < 0) {
            throw new IllegalArgumentException("defaultLimit must be >= 0: " + defaultLimit);
        }
        for (var entry : explicitTiers.entrySet()) {
            int val = entry.getValue();
            if (val < -1) {
                throw new IllegalArgumentException("Tier limit for '" + entry.getKey() + "' must be >= -1: " + val);
            }
        }
    }

    /** Evaluates this policy against a permission check predicate, player meta, and effective permission map. */
    public int resolve(
            Predicate<String> hasPermission,
            UserMeta meta,
            Map<String, Boolean> effectivePermissions
    ) {
        if (bypassPermission != null && !bypassPermission.isEmpty() && hasPermission.test(bypassPermission)) {
            return Integer.MAX_VALUE;
        }
        int fromMeta = parseMetaLimit(meta);
        if (fromMeta >= 0) {
            return fromMeta;
        }
        int best = resolveExplicitTiers(hasPermission);
        int fromPrefix = resolvePrefixedNodes(effectivePermissions);
        best = Math.max(best, fromPrefix);
        return best >= 0 ? best : defaultLimit;
    }

    private int parseMetaLimit(UserMeta meta) {
        if (metaKey.isEmpty()) return -1;
        String raw = meta.metaValue(metaKey);
        if (raw == null) return -1;
        int parsed = parsePositiveOrUnlimited(raw);
        if (parsed < 0) {
            LOGGER.warn("Ignoring invalid numeric limit '{}' for meta key '{}'", raw, metaKey);
        }
        return parsed;
    }

    private int resolveExplicitTiers(Predicate<String> hasPermission) {
        int best = -1;
        for (var entry : explicitTiers.entrySet()) {
            if (hasPermission.test(entry.getKey())) {
                int val = entry.getValue();
                if (val == -1 || val == Integer.MAX_VALUE) return Integer.MAX_VALUE;
                best = Math.max(best, val);
            }
        }
        return best;
    }

    private int resolvePrefixedNodes(Map<String, Boolean> effectivePermissions) {
        if (permissionPrefix.isEmpty() || effectivePermissions.isEmpty()) return -1;
        int prefixLen = permissionPrefix.length();
        int best = -1;
        for (var entry : effectivePermissions.entrySet()) {
            if (!Boolean.TRUE.equals(entry.getValue())) continue;
            String node = entry.getKey();
            if (node.length() <= prefixLen || !node.regionMatches(true, 0, permissionPrefix, 0, prefixLen)) {
                continue;
            }
            int parsed = parsePositiveOrUnlimited(node.substring(prefixLen));
            if (parsed == Integer.MAX_VALUE) return Integer.MAX_VALUE;
            if (parsed >= 0) best = Math.max(best, parsed);
        }
        return best;
    }

    static int parsePositiveOrUnlimited(String raw) {
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) return -1;
        if ("*".equals(trimmed) || "-1".equals(trimmed) || "unlimited".equalsIgnoreCase(trimmed)) {
            return Integer.MAX_VALUE;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            return parsed >= 0 ? parsed : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}

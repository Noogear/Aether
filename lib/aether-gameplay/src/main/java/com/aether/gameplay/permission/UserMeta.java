package com.aether.gameplay.permission;

import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable, backend-agnostic player permission metadata snapshot (zero LuckPerms API leakage).
 */
public record UserMeta(
        String primaryGroup,
        Set<String> groups,
        @Nullable String prefix,
        @Nullable String suffix,
        int weight,
        Map<String, String> meta
) {
    public static final UserMeta EMPTY = new UserMeta("default", Set.of(), null, null, 0, Map.of());

    public UserMeta {
        primaryGroup = Objects.requireNonNull(primaryGroup, "primaryGroup");
        groups = Set.copyOf(Objects.requireNonNull(groups, "groups"));
        meta = Map.copyOf(Objects.requireNonNull(meta, "meta"));
    }

    public @Nullable String metaValue(String key) {
        return meta.get(Objects.requireNonNull(key, "key"));
    }
}

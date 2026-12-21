package com.aether.gameplay.protection;

import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable identity of a spatial region (e.g. skyblock island, plot, town, or fallback world)
 * used as a unified quota bucket across {@code AetherMinions}, {@code AetherChests}, and {@code AetherShop}.
 */
public record RegionIdentity(String scope, String regionId, @Nullable UUID ownerId) {

    public RegionIdentity {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(regionId, "regionId");
        if (scope.isBlank()) throw new IllegalArgumentException("scope cannot be blank");
        if (regionId.isBlank()) throw new IllegalArgumentException("regionId cannot be blank");
    }

    public static RegionIdentity world(String worldName) {
        return new RegionIdentity("world", worldName, null);
    }

    /** Stable composite key ({@code scope:regionId}) suitable for database/map persistence. */
    public String storageKey() {
        return scope + ":" + regionId;
    }
}

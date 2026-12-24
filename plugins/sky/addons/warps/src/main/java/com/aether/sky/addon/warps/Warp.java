package com.aether.sky.addon.warps;

import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;

import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

record Warp(UUID id, UUID island, IslandSpot spot, Listing listing, Access access, long promoted, long revision, long visits) {
    record Listing(String label, String category, long price, String search) {
        Listing(String label, String category, long price) {
            this(label, category, price, (label + " " + category).toLowerCase(java.util.Locale.ROOT));
            if (label.isBlank() || label.length() > 32 || category.isBlank() || category.length() > 16) throw new SkyProblem("errors.text");
            if (search.chars().anyMatch(Character::isISOControl) || price < 0) throw new SkyProblem("errors.invalid");
        }

        boolean matches(com.aether.engine.ui.view.core.QueryFilterState filter) {
            return (!filter.hasCategory() || category.equalsIgnoreCase(filter.category()))
                    && filter.matchesText(search);
        }
    }

    record Access(String hash, Set<UUID> allowed, long lockedUntil) {
        static Set<UUID> parse(String input) {
            if (input.isBlank()) return Set.of();
            if (input.length() > 1024) throw new SkyProblem("errors.text");
            return Arrays.stream(input.split(",")).map(String::strip).map(UUID::fromString).collect(Collectors.toUnmodifiableSet());
        }
        String encode() { return allowed.stream().map(UUID::toString).sorted().collect(Collectors.joining(",")); }
        boolean open(UUID player, long now) { return now >= lockedUntil && (allowed.isEmpty() || allowed.contains(player)); }
    }

    void checkRevision(@org.jspecify.annotations.Nullable String expected) {
        if (!Long.toString(revision).equals(expected)) throw new SkyProblem("addons.stale");
    }

    Warp move(IslandSpot point) { return new Warp(id, island, point, listing, access, promoted, revision + 1, visits); }
    Warp promote(long until) { return new Warp(id, island, spot, listing, access, until, revision + 1, visits); }
    Warp visited() { return new Warp(id, island, spot, listing, access, promoted, revision, visits + 1); }
}

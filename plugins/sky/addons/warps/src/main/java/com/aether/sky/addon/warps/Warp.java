package com.aether.sky.addon.warps;

import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

record Warp(UUID id, UUID island, IslandSpot spot, Listing listing, Access access,
           long promoted, long revision, long visits, long createdAtMs) {
    Warp(UUID id, UUID island, IslandSpot spot, Listing listing, Access access,
         long promoted, long revision, long visits) {
        this(id, island, spot, listing, access, promoted, revision, visits, 0L);
    }
    record Listing(String label, String category, long price, String search) {
        Listing(String label, String category, long price) {
            this(label, category, price, (label + " " + category).toLowerCase(Locale.ROOT));
            if (label.isBlank() || label.length() > 32 || category.length() > 16) throw new SkyProblem("errors.text");
            if (search.chars().anyMatch(Character::isISOControl) || price < 0) throw new SkyProblem("errors.invalid");
        }

        String category(String defaultName) {
            return category.isEmpty() ? defaultName : category;
        }

        boolean matches(QueryFilterState filter, String defaultName) {
            if (filter.hasCategory() && !category(defaultName).equalsIgnoreCase(filter.category())) return false;
            if (category.isEmpty() && filter.hasQuery()) return filter.matchesText(search + defaultName);
            return filter.matchesLower(search);
        }
    }

    record Access(String hash, Set<UUID> allowed, long lockedUntil) {
        static final int MAX_ALLOWED = 25;

        Access {
            allowed = Set.copyOf(allowed);
            if (allowed.size() > MAX_ALLOWED) throw new SkyProblem("errors.limit");
        }

        static Set<UUID> parse(String input) {
            if (input.isBlank()) return Set.of();
            if (input.length() > 1024) throw new SkyProblem("errors.text");
            Set<UUID> out = Arrays.stream(input.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                    .map(UUID::fromString).collect(Collectors.toUnmodifiableSet());
            if (out.size() > MAX_ALLOWED) throw new SkyProblem("errors.limit");
            return out;
        }
        String encode() { return allowed.stream().map(UUID::toString).sorted().collect(Collectors.joining(",")); }
        boolean open(UUID player, long now) { return now >= lockedUntil && (allowed.isEmpty() || allowed.contains(player)); }
        boolean hasPassword() { return !hash.isEmpty(); }
    }

    boolean isPubliclyOpen(SkyService sky, long now) {
        Island target = sky.island(island);
        return target != null && !sky.locked(target.id(), spot.world())
                && !access.hasPassword() && access.allowed().isEmpty() && access.lockedUntil() <= now;
    }

    void checkRevision(@Nullable String expected) {
        if (!Long.toString(revision).equals(expected)) throw new SkyProblem("addons.stale");
    }

    Warp move(IslandSpot point) { return new Warp(id, island, point, listing, access, promoted, revision + 1, visits, createdAtMs); }
    Warp promote(long until) { return new Warp(id, island, spot, listing, access, until, revision + 1, visits, createdAtMs); }
    Warp visited() { return new Warp(id, island, spot, listing, access, promoted, revision, visits + 1, createdAtMs); }
}

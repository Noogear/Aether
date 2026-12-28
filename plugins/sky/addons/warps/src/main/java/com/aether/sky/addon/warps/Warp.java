package com.aether.sky.addon.warps;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.HashSet;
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
    record Listing(String label, String category, long price, String description, String icon, String search) {
        Listing(String label, String category, long price) {
            this(label, category, price, "", "");
        }

        Listing(String label, String category, long price, String description, String icon) {
            this(label, category, price, description, icon, search(label, category, description));
        }

        Listing {
            if (label.isBlank() || label.length() > 32 || category.length() > 16 || icon.length() > 128) {
                throw new SkyProblem("errors.text");
            }
            if (search.chars().anyMatch(Character::isISOControl) || price < 0) throw new SkyProblem("errors.invalid");
        }

        private static String search(String label, String category, String description) {
            String text = description.isEmpty() ? "" : " " + SafeMiniMessage.plainText(
                    SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, description));
            return (label + " " + category + text).toLowerCase(Locale.ROOT);
        }

        static String checkedDescription(String text, int limit) {
            int maxRaw = limit * 3;
            var result = SafeMiniMessage.parseAndValidate(SafeMiniMessage.SafeProfile.SAFE_USER, text, 0, limit, maxRaw);
            if (!(result instanceof SafeMiniMessage.ParseResult.Ok ok) || ok.canonicalRaw().length() > maxRaw) {
                throw new SkyProblem("errors.text");
            }
            return ok.canonicalRaw();
        }

        String category(String defaultName) {
            return category.isEmpty() ? defaultName : category;
        }

        boolean matches(QueryFilterState filter, String defaultName) {
            if (filter.hasCategory() && !category(defaultName).equalsIgnoreCase(filter.category())) return false;
            if (category.isEmpty() && filter.hasQuery() && !filter.matchesLower(search)) return filter.matchesText(label + " " + defaultName);
            return filter.matchesLower(search);
        }
    }

    record Access(String hash, Set<UUID> allowed, long lockedUntil, boolean published, boolean whitelist, boolean locked) {
        static final Access PUBLIC = new Access("", Set.of(), 0L, true, false, false);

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
        boolean locked(long now) { return locked || now < lockedUntil; }
        boolean open(UUID player, long now) { return published && !locked(now) && (!whitelist || allowed.contains(player)); }
        Access visible(boolean value) { return new Access(hash, allowed, lockedUntil, value, whitelist, locked); }
        Access gate(boolean value) { return new Access(hash, allowed, lockedUntil, published, value, locked); }
        Access lock(boolean permanent, long until) { return new Access(hash, allowed, until, published, whitelist, permanent); }
        Access password(String value) { return new Access(value, allowed, lockedUntil, published, whitelist, locked); }
        Access allow(UUID id, boolean add) {
            var next = new HashSet<>(allowed);
            if (add) next.add(id);
            else next.remove(id);
            return new Access(hash, next, lockedUntil, published, whitelist, locked);
        }

        boolean hasPassword() { return !hash.isEmpty(); }
        boolean unrestricted(long now) { return published && !hasPassword() && !whitelist && !locked(now); }
    }

    boolean discoverable(SkyService sky, WarpConfig.Directory rules, UUID actor, @Nullable UUID own,
                         long now, boolean exactOrSaved) {
        if (sky.island(island) == null || sky.banned(island, actor)) return false;
        if (island.equals(own)) return true;
        if (!listed(sky, rules, now)) return false;
        if (rules.showRestricted() || (!access.hasPassword() && !access.whitelist())) return true;
        return exactOrSaved && access.open(actor, now) && !sky.locked(island, spot.world());
    }

    private boolean listed(SkyService sky, WarpConfig.Directory rules, long now) {
        if (!rules.published() || !access.published() || !rules.active(sky, island, now)) return false;
        return !rules.hideLocked() || (!access.locked(now) && !sky.locked(island, spot.world()));
    }

    boolean publiclyOpen(SkyService sky, long now, WarpConfig.Directory policy) {
        if (!policy.published() || !access.unrestricted(now)) return false;
        return sky.island(island) != null && !sky.locked(island, spot.world()) && policy.active(sky, island, now);
    }

    Warp edit(Listing details, Access rights) {
        // Making an advertised warp private relinquishes its slot in the same database update.
        long until = promoted > 0 && !rights.unrestricted(System.currentTimeMillis()) ? 0L : promoted;
        return new Warp(id, island, spot, details, rights, until, revision + 1, visits, createdAtMs);
    }

    Warp access(Access rights) { return edit(listing, rights); }

    void checkRevision(@Nullable String expected) {
        if (!Long.toString(revision).equals(expected)) throw new SkyProblem("addons.stale");
    }

    Warp move(IslandSpot point) { return new Warp(id, island, point, listing, access, promoted, revision + 1, visits, createdAtMs); }
    Warp promote(long until) { return new Warp(id, island, spot, listing, access, until, revision + 1, visits, createdAtMs); }
    Warp visited() { return new Warp(id, island, spot, listing, access, promoted, revision, visits + 1, createdAtMs); }
}

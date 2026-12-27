package com.aether.sky.app;

import com.aether.sky.api.Island;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.RoleLadder;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

// Mutations run on a detached copy, published to readers only after the versioned transaction commits.
final class IslandData {
    record Role(int priority, TriStateBitSet bits) {}
    record Member(String role, TriStateBitSet bits) {}
    record Coop(long expires, boolean logout, String role) {}
    record WorldRole(TriStateBitSet bits, @Nullable String template) {}

    /** Per-world spatial permissions, visitor lock/preset, environment rules, and role/member overrides. */
    static final class WorldAccess {
        String preset = "private";
        boolean locked = true;
        TriStateBitSet visitors = TriStateBitSet.EMPTY;
        TriStateBitSet rules = TriStateBitSet.EMPTY;
        final Map<String, WorldRole> roles = new HashMap<>();
        final Map<UUID, TriStateBitSet> members = new HashMap<>();

        WorldAccess copy() {
            WorldAccess next = new WorldAccess();
            next.preset = preset;
            next.locked = locked;
            next.visitors = visitors;
            next.rules = rules;
            next.roles.putAll(roles);
            next.members.putAll(members);
            return next;
        }

        boolean sameHeader(WorldAccess other) {
            return locked == other.locked && Objects.equals(preset, other.preset)
                    && visitors.equals(other.visitors) && rules.equals(other.rules);
        }

        boolean sameContent(WorldAccess other) {
            return sameHeader(other) && roles.equals(other.roles) && members.equals(other.members);
        }
    }

    final UUID id;
    final long slot;
    final String mode;
    final long created;
    final Map<String, Role> roles = new HashMap<>();
    final Map<UUID, Member> members = new HashMap<>();
    final Map<UUID, Coop> coops = new HashMap<>();
    final Set<UUID> bans = new HashSet<>();
    final Map<String, String> meta = new HashMap<>();
    final Map<String, IslandSpot> homes = new HashMap<>();
    final Map<String, WorldAccess> worlds = new HashMap<>();
    IslandStatus status;
    Island.Area area;
    UUID owner;
    String name;
    String blueprint;
    long version;
    private volatile @Nullable Island cachedView;

    IslandData(Island island, IslandStatus status, long slot, String mode, long created) {
        id = island.id();
        owner = island.owner();
        name = island.name();
        area = island.area();
        blueprint = island.blueprint();
        version = island.version();
        this.status = status;
        this.slot = slot;
        this.mode = mode;
        this.created = created;
    }

    IslandData copy() {
        IslandData next = new IslandData(view(), status, slot, mode, created);
        next.roles.putAll(roles);
        next.members.putAll(members);
        next.coops.putAll(coops);
        next.bans.addAll(bans);
        next.meta.putAll(meta);
        next.homes.putAll(homes);
        worlds.forEach((k, v) -> next.worlds.put(k, v.copy()));
        return next;
    }

    Island view() {
        Island cached = cachedView;
        if (cached != null && cached.version() == version
                && cached.owner().equals(owner) && cached.name().equals(name)
                && cached.area().equals(area) && cached.blueprint().equals(blueprint)) {
            return cached;
        }
        Island built = new Island(id, owner, name, area, blueprint, version);
        cachedView = built;
        return built;
    }

    void transition(IslandStatus next) { status = status.transition(next); }

    boolean coop(UUID player) {
        Coop grant = coops.get(player);
        return grant != null && grant.expires > System.currentTimeMillis();
    }

    @Nullable WorldAccess world(String worldKey) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        return worlds.get(worldKey);
    }

    WorldAccess ensureWorld(String worldKey, IslandPermissions flags) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        WorldAccess existing = worlds.get(worldKey);
        if (existing != null) return existing;
        WorldAccess created = flags.newWorldAccess(worldKey, roles);
        worlds.put(worldKey, created);
        return created;
    }

    boolean lockedIn(String worldKey, IslandPermissions flags) {
        WorldAccess wa = world(worldKey);
        return wa != null ? wa.locked : flags.worldPolicy(worldKey).defaultLocked();
    }

    boolean canUseHome(String key, String worldKey, UUID player, boolean memberTrip, boolean bypass, IslandPermissions flags) {
        if (!memberTrip && !key.equals(meta.getOrDefault("primary", "main"))) return false;
        if (!members.containsKey(player)) return !memberTrip;
        return bypass || flags.allowed(this, worldKey, player, "home");
    }

    boolean mayEnter(String worldKey, UUID player, IslandPermissions flags) {
        return mayEnter(world(worldKey), flags.worldPolicy(worldKey), player);
    }

    boolean mayEnter(@Nullable WorldAccess access, CompiledWorldPolicy policy, UUID player) {
        if (bans.contains(player)) return false;
        return !(access == null ? policy.defaultLocked() : access.locked) || members.containsKey(player) || coop(player);
    }

    Map<String, Boolean> worldLocks() {
        if (worlds.isEmpty()) return Map.of();
        Map<String, Boolean> out = new HashMap<>(worlds.size() * 2);
        worlds.forEach((key, wa) -> out.put(key, wa.locked));
        return Map.copyOf(out);
    }

    String role(UUID player) {
        if (owner.equals(player)) return "owner";
        Member member = members.get(player);
        if (member != null) return member.role;
        return coop(player) ? coops.get(player).role : "visitor";
    }

    int priority(UUID player) {
        if (owner.equals(player)) return RoleLadder.OWNER;
        Role role = roles.get(role(player));
        return role == null ? 0 : role.priority;
    }

    void renameRoleEverywhere(String oldKey, String newKey) {
        Role existing = roles.remove(oldKey);
        if (existing != null) roles.put(newKey, existing);
        members.replaceAll((id, m) -> m.role().equals(oldKey) ? new Member(newKey, m.bits()) : m);
        coops.replaceAll((id, c) -> c.role().equals(oldKey) ? new Coop(c.expires(), c.logout(), newKey) : c);
        for (WorldAccess wa : worlds.values()) {
            WorldRole wr = wa.roles.remove(oldKey);
            if (wr != null) wa.roles.put(newKey, wr);
        }
    }

    void deleteRoleEverywhere(String role) {
        roles.remove(role);
        members.replaceAll((id, m) -> m.role().equals(role) ? new Member("member", m.bits()) : m);
        coops.replaceAll((id, c) -> c.role().equals(role) ? new Coop(c.expires(), c.logout(), "coop") : c);
        for (WorldAccess wa : worlds.values()) wa.roles.remove(role);
    }

    void removeMemberOverrides(UUID player) {
        for (WorldAccess wa : worlds.values()) wa.members.remove(player);
    }

    boolean removeMember(UUID player) {
        removeMemberOverrides(player);
        return members.remove(player) != null;
    }

    void transferOwner(UUID previous, UUID next) {
        owner = next;
        members.put(next, new Member("owner", TriStateBitSet.EMPTY));
        members.put(previous, new Member("member", TriStateBitSet.EMPTY));
        removeMemberOverrides(next);
        removeMemberOverrides(previous);
    }

    void validate() {
        if (!members.containsKey(owner) || !"owner".equals(members.get(owner).role)) {
            throw new IllegalStateException("Invalid island owner");
        }
        for (var entry : members.entrySet()) {
            String role = entry.getValue().role;
            if (!entry.getKey().equals(owner) && !roles.containsKey(role)) {
                throw new IllegalStateException("Invalid member role");
            }
            if (bans.contains(entry.getKey())) throw new IllegalStateException("Banned member");
        }
        for (WorldAccess wa : worlds.values()) {
            for (String roleKey : wa.roles.keySet()) {
                if (!roles.containsKey(roleKey)) throw new IllegalStateException("Invalid world role: " + roleKey);
            }
        }
    }
}

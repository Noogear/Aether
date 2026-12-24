package com.aether.sky.app;

import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.Island;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.RoleLadder;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

// Mutations run on a detached copy, published to readers only after the versioned transaction commits.
final class IslandData {
    record Role(int priority, TriStateBitSet bits, @Nullable String template) {}
    record Member(String role, TriStateBitSet bits) {}
    record Coop(long expires, boolean logout, String role) {}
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
    IslandStatus status;
    Island.Area area;
    UUID owner;
    String name;
    String blueprint;
    boolean locked;
    long version;
    String preset = "private";
    TriStateBitSet visitors = TriStateBitSet.EMPTY;
    TriStateBitSet rules = TriStateBitSet.EMPTY;
    private volatile @Nullable Island cachedView;

    IslandData(Island island, IslandStatus status, long slot, String mode, long created) {
        id = island.id();
        owner = island.owner();
        name = island.name();
        area = island.area();
        blueprint = island.blueprint();
        locked = island.locked();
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
        next.preset = preset;
        next.visitors = visitors;
        next.rules = rules;
        return next;
    }

    Island view() {
        Island cached = cachedView;
        if (cached != null && cached.version() == version && cached.locked() == locked
                && cached.owner().equals(owner) && cached.name().equals(name)
                && cached.area().equals(area) && cached.blueprint().equals(blueprint)) {
            return cached;
        }
        Island built = new Island(id, owner, name, area, blueprint, locked, version);
        cachedView = built;
        return built;
    }

    void transition(IslandStatus next) { status = status.transition(next); }

    boolean coop(UUID player) {
        Coop grant = coops.get(player);
        return grant != null && grant.expires > System.currentTimeMillis();
    }

    boolean mayEnter(UUID player) {
        return !bans.contains(player) && (!locked || members.containsKey(player) || coop(player));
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

    void validate() {
        if (!members.containsKey(owner) || !"owner".equals(members.get(owner).role)) throw new IllegalStateException("Invalid island owner");
        for (var entry : members.entrySet()) {
            String role = entry.getValue().role;
            if (!entry.getKey().equals(owner) && !roles.containsKey(role)) throw new IllegalStateException("Invalid member role");
            if (bans.contains(entry.getKey())) throw new IllegalStateException("Banned member");
        }
    }
}

package com.aether.sky.app.island;

import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TemplateHierarchy;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Editable island revision. A detached copy becomes visible only after its transaction commits. */
public final class IslandData {
    /** Membership template and personal permission overrides. */
    public record Member(String template, TriStateBitSet bits, long joinedAt) {
        public Member(String template, TriStateBitSet bits) {
            this(template, bits, System.currentTimeMillis());
        }
    }
    /** Temporary co-op grant and its expiry conditions. */
    public record Coop(long expires, boolean logout, String template, @Nullable UUID grantedBy,
                       long grantedAt, boolean revokeOwnerOffline, boolean revokeTeamOffline) {
        public Coop revise(long expiry, String role) {
            return new Coop(expiry, logout, role, grantedBy, grantedAt, revokeOwnerOffline, revokeTeamOffline);
        }

        public boolean revoke(boolean ownerOffline, boolean teamOffline) {
            return revokeOwnerOffline && ownerOffline || revokeTeamOffline && teamOffline;
        }
    }
    /** Per-world spatial permissions, visitor lock/preset, environment rules and personal overrides. */
    public static final class WorldAccess {
        private String preset;
        private boolean locked;
        private TriStateBitSet visitors;
        private TriStateBitSet rules;
        private final Map<UUID, TriStateBitSet> members = new HashMap<>();

        public WorldAccess(String preset, boolean locked, TriStateBitSet visitors, TriStateBitSet rules) {
            applyPreset(preset, locked, visitors);
            this.rules = rules;
        }

        public String preset() { return preset; }
        public boolean locked() { return locked; }
        public TriStateBitSet visitors() { return visitors; }
        public TriStateBitSet rules() { return rules; }
        public Map<UUID, TriStateBitSet> members() { return members; }

        public void applyPreset(String preset, boolean locked, TriStateBitSet visitors) {
            this.preset = preset;
            this.locked = locked;
            this.visitors = visitors;
        }

        public void setLocked(boolean locked) { this.locked = locked; }
        public void setVisitors(TriStateBitSet visitors) { this.visitors = visitors; }
        public void setRules(TriStateBitSet rules) { this.rules = rules; }

        WorldAccess copy() {
            WorldAccess next = new WorldAccess(preset, locked, visitors, rules);
            next.members.putAll(members);
            return next;
        }

        public boolean sameHeader(WorldAccess other) {
            return locked == other.locked && Objects.equals(preset, other.preset)
                    && visitors.equals(other.visitors) && rules.equals(other.rules);
        }

        public boolean sameContent(WorldAccess other) {
            return sameHeader(other) && members.equals(other.members);
        }
    }

    private final UUID id;
    private final long slot;
    private final String mode;
    private final long created;
    private TemplateSet templates = TemplateSet.EMPTY;
    private final Map<UUID, Member> members = new HashMap<>();
    private final Map<UUID, Coop> coops = new HashMap<>();
    private final Set<UUID> bans = new HashSet<>();
    private final Map<String, String> meta = new HashMap<>();
    private final Map<String, IslandSpot> homes = new HashMap<>();
    private final Map<String, WorldAccess> worlds = new HashMap<>();
    private IslandStatus status;
    private Island.Area area;
    private UUID owner;
    private String name;
    private String blueprint;
    private String description = "";
    private long lastActiveAt;
    private long version;
    private volatile @Nullable Island cachedView;

    public IslandData(Island island, IslandStatus status, long slot, String mode, long created) {
        cachedView = island;
        id = island.id();
        owner = island.owner();
        name = island.rawName();
        area = island.area();
        blueprint = island.blueprint();
        version = island.version();
        this.status = status;
        this.slot = slot;
        this.mode = mode;
        this.lastActiveAt = created;
        this.created = created;
    }

    public UUID id() { return id; }
    public long slot() { return slot; }
    public String mode() { return mode; }
    public long created() { return created; }
    public Map<String, PermissionTemplate> templates() { return templates.view(); }
    public void setTemplates(TemplateSet values) { templates = values; }
    public void putTemplate(String id, PermissionTemplate value) { templates = templates.with(id, value); }
    public Map<UUID, Member> members() { return members; }
    public Map<UUID, Coop> coops() { return coops; }
    public Set<UUID> bans() { return bans; }
    public Map<String, String> meta() { return meta; }
    public Map<String, IslandSpot> homes() { return homes; }
    public PermissionTemplate requireTemplate(String id) {
        var value = templates().get(id);
        if (value == null) throw new SkyProblem("errors.unknown-template");
        return value;
    }

    public Map<String, WorldAccess> worlds() { return worlds; }
    public Island.Area area() { return area; }
    public IslandStatus status() { return status; }
    public UUID owner() { return owner; }
    public String name() { return name; }
    public String blueprint() { return blueprint; }
    public long version() { return version; }

    public long lastActiveAt() { return lastActiveAt; }
    public void lastActiveAt(long time) { lastActiveAt = time; }
    public String description() { return description; }
    public void describe(String text) { description = Objects.requireNonNull(text); }
    public void rename(String name) { this.name = name; }
    public void resize(Island.Area area) { this.area = area; }
    public void setBlueprint(String blueprint) { this.blueprint = blueprint; }
    public void advanceVersion() { version++; }

    public IslandData copy() {
        IslandData next = new IslandData(view(), status, slot, mode, created);
        next.description = description;
        next.lastActiveAt = lastActiveAt;
        next.templates = templates;
        next.members.putAll(members);
        next.coops.putAll(coops);
        next.bans.addAll(bans);
        next.meta.putAll(meta);
        next.homes.putAll(homes);
        worlds.forEach((k, v) -> next.worlds.put(k, v.copy()));
        return next;
    }

    public static final String VISIT_HOME = "@visit";

    public String defaultHome(boolean member) {
        if (!member && homes.containsKey(VISIT_HOME)) return VISIT_HOME;
        return meta.getOrDefault("primary", "main");
    }

    public boolean addsMemberHome(String name) {
        return !VISIT_HOME.equals(name) && !homes.containsKey(name);
    }

    public int homeCount() {
        return homes.size() - (homes.containsKey(VISIT_HOME) ? 1 : 0);
    }

    public void resetHomes(IslandSpot main) {
        homes.clear();
        meta.remove("primary");
        homes.put("main", main);
    }

    public Island view() {
        Island cached = cachedView;
        if (cached != null && cached.version() == version
                && cached.owner().equals(owner) && cached.rawName().equals(name)
                && cached.area().equals(area) && cached.blueprint().equals(blueprint)) {
            return cached;
        }
        Island built = new Island(id, owner, name, area, blueprint, version);
        cachedView = built;
        return built;
    }

    public void transition(IslandStatus next) { status = status.transition(next); }

    public boolean coop(UUID player) {
        return coop(coops, player);
    }

    static boolean coop(Map<UUID, Coop> coops, UUID player) {
        Coop grant = coops.get(player);
        return grant != null && grant.expires > System.currentTimeMillis();
    }

    public @Nullable WorldAccess world(String worldKey) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        return worlds.get(worldKey);
    }

    public boolean mayEnter(@Nullable WorldAccess access, boolean defaultLocked, UUID player) {
        if (bans.contains(player)) return false;
        return !(access == null ? defaultLocked : access.locked) || members.containsKey(player) || coop(player);
    }

    public String template(UUID player) {
        if (owner.equals(player)) return "owner";
        Member member = members.get(player);
        if (member != null) return member.template;
        return coop(player) ? coops.get(player).template : "visitor";
    }

    public int priority(UUID player) { return priority(player, template(player)); }

    private int priority(UUID player, String key) {
        if (owner.equals(player)) return TemplateHierarchy.OWNER;
        PermissionTemplate template = templates().get(key);
        return template == null ? 0 : template.priority();
    }

    public void deleteTemplate(String template) {
        templates = templates.without(template);
        members.replaceAll((id, m) -> m.template().equals(template) ? new Member("member", m.bits(), m.joinedAt()) : m);
        coops.replaceAll((id, c) -> c.template().equals(template) ? c.revise(c.expires(), "coop") : c);
    }

    void removeMemberOverrides(UUID player) {
        for (WorldAccess wa : worlds.values()) wa.members.remove(player);
    }

    public boolean removeMember(UUID player) {
        removeMemberOverrides(player);
        return members.remove(player) != null;
    }

    public void transferOwner(UUID previous, UUID next, String adminRole) {
        if (!templates().containsKey(adminRole)) adminRole = "manager";
        requireTemplate(adminRole);
        owner = next;
        members.put(next, new Member("owner", TriStateBitSet.EMPTY, members.get(next).joinedAt()));
        members.put(previous, new Member(adminRole, TriStateBitSet.EMPTY, members.get(previous).joinedAt()));
        removeMemberOverrides(next);
        removeMemberOverrides(previous);
    }

    public void validate() {
        if (!members.containsKey(owner) || !"owner".equals(members.get(owner).template)) {
            throw new IllegalStateException("Invalid island owner");
        }
        for (var entry : members.entrySet()) {
            String template = entry.getValue().template;
            if (!entry.getKey().equals(owner) && !templates().containsKey(template)) {
                throw new IllegalStateException("Invalid member template");
            }
            if (bans.contains(entry.getKey())) throw new IllegalStateException("Banned member");
        }
        validateTemporary();
        PermissionTemplate.validateAll(templates(), worlds.keySet());
        for (var world : worlds.values()) {
            if (!members.keySet().containsAll(world.members.keySet()) || world.members.containsKey(owner)) {
                throw new IllegalStateException("Invalid personal permission target");
            }
        }
    }

    private void validateTemporary() {
        for (UUID id : coops.keySet()) {
            if (members.containsKey(id) || bans.contains(id)) throw new IllegalStateException("Invalid temporary grant");
        }
        for (var grant : coops.values()) {
            if (grant.expires() <= 0 || !templates().containsKey(grant.template())) throw new IllegalStateException("Invalid co-op template: " + grant.template());
        }
    }

    public boolean sameWorlds(IslandData next) {
        if (worlds.size() != next.worlds.size()) return false;
        for (var entry : worlds.entrySet()) {
            var after = next.worlds.get(entry.getKey());
            if (after == null || !entry.getValue().sameContent(after)) return false;
        }
        return true;
    }
}

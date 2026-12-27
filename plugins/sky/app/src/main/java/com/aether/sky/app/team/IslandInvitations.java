package com.aether.sky.app.team;

import com.aether.engine.runtime.AetherScheduler;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPermissions;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** Owns pending island invitations and their expiry. */
public final class IslandInvitations {
    private record Invitation(UUID sender, long until) {}

    private final Cache<UUID, ConcurrentHashMap<UUID, Invitation>> invitations =
            Caffeine.newBuilder().maximumSize(10_000).expireAfterAccess(Duration.ofHours(1).plusSeconds(1)).build();
    private final AetherScheduler scheduler;
    private final IslandPermissions flags;
    private final BiConsumer<UUID, UUID> refresh;

    public IslandInvitations(AetherScheduler scheduler, IslandPermissions flags, BiConsumer<UUID, UUID> refresh) {
        this.scheduler = scheduler;
        this.flags = flags;
        this.refresh = refresh;
    }

    public void send(UUID target, UUID sender, UUID island, long ttlMs) {
        var invitation = new Invitation(sender, System.currentTimeMillis() + ttlMs);
        invitations.get(target, ignored -> new ConcurrentHashMap<>()).put(island, invitation);
        scheduler.runAsyncDelayed(ttlMs + 500, () -> {
            var inbox = invitations.getIfPresent(target);
            if (inbox == null || inbox.remove(island, invitation)) refresh.accept(island, target);
        });
    }

    public void clearInvitationsForIsland(UUID islandId) {
        for (var inbox : invitations.asMap().values()) inbox.remove(islandId);
    }

    public boolean hasInvitation(UUID island, UUID target) {
        return invitation(island, target) != null;
    }

    private @org.jspecify.annotations.Nullable Invitation invitation(UUID island, UUID target) {
        var inbox = invitations.getIfPresent(target);
        var invite = inbox == null ? null : inbox.get(island);
        return invite != null && invite.until > System.currentTimeMillis() ? invite : null;
    }

    public boolean invited(Entry entry, UUID target) {
        var invite = invitation(entry.id(), target);
        var access = entry.access();
        return invite != null && access.members().contains(invite.sender) && access.allowedIsland(invite.sender, "invite");
    }

    public boolean invited(IslandData data, UUID target) {
        var invite = invitation(data.id(), target);
        return invite != null && data.members().containsKey(invite.sender) && flags.allowedIsland(data, invite.sender, "invite");
    }

    public List<UUID> inbox(UUID id) {
        var inbox = invitations.getIfPresent(id);
        if (inbox == null) return List.of();
        long now = System.currentTimeMillis();
        return inbox.entrySet().stream().filter(entry -> entry.getValue().until > now)
                .map(java.util.Map.Entry::getKey).toList();
    }

    public void revoke(UUID island, UUID target) {
        var inbox = invitations.getIfPresent(target);
        if (inbox != null) inbox.remove(island);
    }

    public void decline(UUID island, UUID actor) {
        var inbox = invitations.getIfPresent(actor);
        var invite = inbox == null ? null : inbox.get(island);
        if (invite == null || invite.until <= System.currentTimeMillis() || !inbox.remove(island, invite)) {
            throw new SkyProblem("errors.expired");
        }
        refresh.accept(island, actor);
    }

    public void clearInbox(UUID actor) { invitations.invalidate(actor); }
}

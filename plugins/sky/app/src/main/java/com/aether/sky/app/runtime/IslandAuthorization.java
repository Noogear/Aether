package com.aether.sky.app.runtime;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService.TemplateRank;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandAccessSnapshot;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Implements SkyService authorization queries, lock checks, and exclusive per-island transactions. */
public final class IslandAuthorization {
    private final SkyRuntime sky;

    IslandAuthorization(SkyRuntime sky) {
        this.sky = sky;
    }

    public Island requireMembership(Player player) {
        Island island = sky.member(player.getUniqueId());
        if (island == null) throw new SkyProblem("errors.membership");
        return island;
    }

    public IslandData require(Player player, String permission) {
        if (!sky.ready()) throw new SkyProblem("loading");
        UUID id = player.getUniqueId();
        Island island = requireMembership(player);
        var data = sky.repo.cached(island.id());
        if (data == null) throw new SkyProblem("loading");
        return checkMember(data, id, permission, sky.worldDirectory.canonicalKey(player.getWorld()), null);
    }

    private IslandData checkMember(IslandData data, UUID id, String permission, @Nullable String worldKey, @Nullable String source) {
        if (!sky.ready() || !sky.repo.directory.active(data.id())) throw new SkyProblem("errors.stale");
        if (!data.members().containsKey(id)) throw new SkyProblem("errors.membership");
        if (permission.isEmpty()) return data;
        if (worldKey == null && sky.flags.isWorldScoped(permission)) throw new SkyProblem("errors.world");
        if (!sky.flags.allowedAt(data, id, permission, worldKey, source)) throw new SkyProblem("errors.denied", permission);
        return data;
    }

    boolean locked(UUID id, WorldDirectory.@Nullable WorldEntry dim) {
        if (dim == null) return false;
        if (!sky.ready()) return true;
        return sky.repo.directory.locked(id, dim.index());
    }

    private @Nullable IslandAccessSnapshot active(UUID id) {
        var entry = sky.ready() ? sky.repo.directory.entry(id) : null;
        return entry == null || entry.frozen() ? null : entry.access();
    }

    @Nullable TemplateRank authorizedMemberRank(UUID id, UUID player, String permission) {
        var snapshot = active(id);
        if (snapshot == null || !snapshot.members().contains(player)) return null;
        return snapshot.allowedIsland(player, permission) ? snapshot.rank(player) : null;
    }

    boolean allowed(UUID id, UUID player, String permission) {
        var snapshot = active(id);
        return snapshot != null && snapshot.allowedIsland(player, permission);
    }

    boolean allowed(UUID id, WorldDirectory.@Nullable WorldEntry dim, UUID player, String permission) {
        var snapshot = active(id);
        return dim != null && snapshot != null && snapshot.allowed(player, dim.index(), permission);
    }

    <T> CompletableFuture<T> withRevision(Island expected, Function<IslandData, CompletableFuture<T>> task) {
        UUID id = expected.id();
        return sky.withRepository(r -> r.withIslandLock(id, () -> r.load(id).thenCompose(data -> {
            if (!expected.equals(data.view())) throw new SkyProblem("errors.stale");
            return task.apply(data);
        })));
    }

    public <T> CompletableFuture<T> withAccess(
            Island expected, @Nullable String worldKey, @Nullable String source, UUID actor, String permission,
            Function<IslandData, CompletableFuture<T>> task
    ) {
        return withRevision(expected, data -> task.apply(checkMember(data, actor, permission, worldKey, source)));
    }
}

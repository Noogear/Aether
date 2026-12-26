package com.aether.sky.app;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/** Implements SkyService authorization queries, lock checks, and exclusive per-island transactions. */
final class SkyAccess {
    private final SkyRuntime sky;

    SkyAccess(SkyRuntime sky) {
        this.sky = sky;
    }

    <T> CompletableFuture<T> withRepo(Function<IslandRepository, CompletableFuture<T>> fn) {
        IslandRepository r = sky.repo;
        return !sky.ready() || r == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : fn.apply(r);
    }

    IslandData require(Player player, String permission) {
        if (!sky.ready()) throw new SkyProblem("loading");
        UUID id = player.getUniqueId();
        Island island = sky.member(id);
        if (island == null) throw new SkyProblem("errors.membership");
        var data = sky.repo.cached(island.id());
        if (data == null) throw new SkyProblem("loading");
        return checkMember(data, id, permission, sky.skyWorlds.canonicalKey(player.getWorld()));
    }

    CompletableFuture<Island> requireAsync(Player player, String permission) {
        return withRepo(r -> {
            UUID id = player.getUniqueId();
            Island island = sky.member(id);
            if (island == null) return CompletableFuture.failedFuture(new SkyProblem("errors.membership"));
            String worldKey = sky.skyWorlds.canonicalKey(player.getWorld());
            return r.load(island.id()).thenApply(data -> checkMember(data, id, permission, worldKey).view());
        });
    }

    private IslandData checkMember(IslandData data, UUID id, String permission, @Nullable String worldKey) {
        if (!sky.ready() || sky.lifecycle.frozen.contains(data.id)) throw new SkyProblem("errors.stale");
        if (!data.members.containsKey(id)) throw new SkyProblem("errors.membership");
        if (permission.isEmpty()) return data;
        if (worldKey == null && sky.flags.isWorldScoped(permission)) throw new SkyProblem("errors.world");
        if (!sky.flags.allowed(data, worldKey, id, permission)) throw new SkyProblem("errors.denied", permission);
        return data;
    }

    boolean locked(UUID id, @Nullable String canonicalWorldKey) {
        if (canonicalWorldKey == null) return false;
        if (!sky.ready()) return true;
        return sky.repo.directory.locked(id, canonicalWorldKey, sky.flags.worldPolicy(canonicalWorldKey).defaultLocked());
    }

    boolean allowed(UUID id, UUID player, String permission) {
        var data = sky.ready() ? sky.repo.cached(id) : null;
        return data != null && !sky.lifecycle.frozen.contains(id) && sky.flags.allowedIsland(data, player, permission);
    }

    boolean allowed(UUID id, World world, UUID player, String permission) {
        return allowedCanonical(id, sky.skyWorlds.canonicalKey(world), player, permission);
    }

    boolean allowed(UUID id, String worldKey, UUID player, String permission) {
        return allowedCanonical(id, sky.skyWorlds.canonicalKey(worldKey), player, permission);
    }

    private boolean allowedCanonical(UUID id, @Nullable String wk, UUID player, String permission) {
        if (wk == null) return false;
        var data = sky.ready() ? sky.repo.cached(id) : null;
        return data != null && !sky.lifecycle.frozen.contains(id) && sky.flags.allowed(data, wk, player, permission);
    }

    CompletableFuture<Boolean> allowedAsync(UUID id, UUID player, String permission) {
        return withRepo(r -> r.load(id).thenApply(data ->
                !sky.lifecycle.frozen.contains(id) && sky.flags.allowedIsland(data, player, permission)));
    }

    <T> CompletableFuture<T> exclusiveSystem(Island expected, Supplier<CompletableFuture<T>> task) {
        UUID id = expected.id();
        return withRepo(r -> r.locked(id, () -> r.load(id).thenCompose(data -> {
            if (!expected.equals(data.view())) throw new SkyProblem("errors.stale");
            return task.get();
        })));
    }

    <T> CompletableFuture<T> withAccess(
            Island expected, @Nullable String worldKey, UUID actor, String permission,
            Function<IslandData, CompletableFuture<T>> task
    ) {
        UUID id = expected.id();
        return withRepo(r -> r.locked(id, () -> r.load(id).thenCompose(data -> {
            if (!expected.equals(data.view())) throw new SkyProblem("errors.stale");
            return task.apply(checkMember(data, actor, permission, worldKey));
        })));
    }

    CompletableFuture<Void> dirty(UUID id, World world, long[] keys, boolean biomes) {
        ChunkJournal j = sky.storage == null ? null : sky.storage.journal();
        if (j == null) return CompletableFuture.failedFuture(new SkyProblem("loading"));
        Island island = sky.island(id);
        if (island == null) throw new SkyProblem("errors.stale");
        if (!sky.managed(world.getUID())) throw new SkyProblem("errors.world");
        for (long key : keys) {
            if (!island.area().contains(PackedPos.chunkX(key) << 4, PackedPos.chunkZ(key) << 4)) {
                throw new SkyProblem("errors.outside");
            }
        }
        return j.record(id, world, keys, biomes);
    }
}

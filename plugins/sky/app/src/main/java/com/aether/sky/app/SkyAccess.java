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

    Island require(Player player, String permission) {
        UUID id = player.getUniqueId();
        Island island = sky.member(id);
        if (island == null) throw new SkyProblem("errors.membership");
        if (permission.isEmpty()) return island;
        boolean ok = sky.flags.isWorldScoped(permission)
                ? allowed(island.id(), player.getWorld(), id, permission)
                : allowed(island.id(), id, permission);
        if (!ok) throw new SkyProblem("errors.denied", permission);
        return island;
    }

    CompletableFuture<Island> requireAsync(Player player, String permission) {
        return withRepo(r -> {
            UUID id = player.getUniqueId();
            Island m = sky.member(id);
            if (m == null) return CompletableFuture.failedFuture(new SkyProblem("errors.membership"));
            boolean worldScoped = !permission.isEmpty() && sky.flags.isWorldScoped(permission);
            String worldKey = worldScoped ? sky.skyWorlds.canonicalKey(player.getWorld()) : null;
            if (worldScoped && worldKey == null) return CompletableFuture.failedFuture(new SkyProblem("errors.world"));
            return r.load(m.id()).thenApply(data -> {
                if (sky.lifecycle.frozen.contains(m.id())) throw new SkyProblem("errors.stale");
                if (!permission.isEmpty() && !sky.flags.allowed(data, worldKey, id, permission)) {
                    throw new SkyProblem("errors.denied", permission);
                }
                return data.view();
            });
        });
    }

    boolean locked(UUID id, @Nullable String canonicalWorldKey) {
        if (canonicalWorldKey == null) return false;
        if (!sky.ready()) return true;
        var data = sky.repo.cached(id);
        if (data != null) return data.lockedIn(canonicalWorldKey, sky.flags);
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

    CompletableFuture<Boolean> allowedAsync(UUID id, World world, UUID player, String permission) {
        String wk = sky.skyWorlds.canonicalKey(world);
        if (wk == null) return CompletableFuture.completedFuture(false);
        return withRepo(r -> r.load(id).thenApply(data ->
                !sky.lifecycle.frozen.contains(id) && sky.flags.allowed(data, wk, player, permission)));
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
            if (!expected.equals(data.view()) || !data.members.containsKey(actor)) throw new SkyProblem("errors.stale");
            if (!permission.isEmpty() && !sky.flags.allowed(data, worldKey, actor, permission)) {
                throw new SkyProblem("errors.denied", permission);
            }
            return task.apply(data);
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

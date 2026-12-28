package com.aether.sky.app.runtime;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.IslandEffects.Cue;
import com.aether.sky.app.island.IslandData;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Resolves island destinations and rechecks access after warmup. */
public final class IslandTravel {
    private final SkyRuntime sky;

    IslandTravel(SkyRuntime sky) { this.sky = sky; }

    @FunctionalInterface
    interface Eligibility {
        boolean allows(boolean bypass);
    }

    CompletableFuture<Boolean> teleport(
            Player player, IslandData data, Location target, boolean warmup, Eligibility eligible
    ) {
        return sky.plugin.scheduler().supplyOnEntity(player, () -> {
            String key = sky.worldDirectory.canonicalKey(target.getWorld());
            if (key == null) throw new SkyProblem("errors.world");
            boolean bypass = verify(player, data, key, eligible);
            var options = sky.config.teleport().options(target.getWorld().getEnvironment(), warmup, bypass);
            if (options.warmupTicks() > 0) sky.config.effects().play(sky.plugin, player, Cue.WARMUP);
            var directory = sky.repository().directory;
            var expected = data.view();
            return sky.teleports.teleportDetailed(player, target, options, (x, y, z) -> {
                        if (!sky.ready() || !expected.area().contains(x, z)) return false;
                        var entry = directory.entry(expected.id());
                        return entry != null && !entry.frozen() && expected.equals(entry.island());
                    },
                    () -> {
                        verify(player, data, key, eligible);
                        return true;
                    }).thenApply(result -> result.succeeded());
        }).thenCompose(result -> result).whenComplete((ok, error) -> sky.config.effects().play(sky.plugin, player,
                Boolean.TRUE.equals(ok) ? Cue.TELEPORT : Cue.CANCEL));
    }

    private boolean verify(Player player, IslandData data, String key, Eligibility eligible) {
        sky.repository().directory.requireActive(data.view());
        boolean bypass = sky.presence.bypass(player);
        if (!bypass && !sky.enter(data, key, player.getUniqueId())) throw new SkyProblem("errors.locked");
        if (!eligible.allows(bypass)) throw new SkyProblem("errors.return");
        return bypass;
    }

    public void checkFalling(Player player) {
        var rules = sky.config.teleport().restrictions();
        if (rules.preventFallingTeleport() && player.getFallDistance() >= rules.threshold() && !sky.presence.bypass(player)) {
            throw new SkyProblem("errors.falling");
        }
    }

    public CompletableFuture<Boolean> home(Player player, IslandData data, String name, boolean warmup) {
        UUID actor = player.getUniqueId();
        String key = name.isBlank() ? data.defaultHome(data.members().containsKey(actor)) : name;
        var home = data.homes().get(key);
        if (home == null) throw new SkyProblem("errors.unknown-home", key);
        Location target = home.location(sky);
        String targetWorldKey = sky.worldDirectory.canonicalKey(target.getWorld());
        if (targetWorldKey == null) throw new SkyProblem("errors.world");
        boolean memberTrip = !name.isBlank() || data.members().containsKey(actor);
        return teleport(player, data, target, warmup,
                bypass -> sky.flags.canUseHome(data, key, targetWorldKey, actor, memberTrip, bypass));
    }

    public CompletableFuture<Boolean> admin(Player player, Island island, String key) {
        if (key.isBlank()) return sky.repo.load(island.id()).thenCompose(data -> home(player, data, "", false));
        World world = sky.worldDirectory.byName(key);
        var dim = sky.worldDirectory.find(world);
        if (dim == null) throw new SkyProblem("errors.world");
        UUID actor = player.getUniqueId();
        return sky.access.withRevision(island, old -> sky.plugin.scheduler().supplyOnEntity(player, () -> {
            if (!sky.presence.bypass(player) && !sky.enter(old, dim.key(), actor)) throw new SkyProblem("errors.locked");
            return prepareDimension(old, world, dim.dim().environment(), actor);
        }).thenCompose(task -> task)).thenCompose(data ->
                teleport(player, data, sky.placement.spawn(data.view(), world), false, bypass -> true));
    }

    private CompletableFuture<IslandData> prepareDimension(IslandData old, World world, World.Environment env, UUID actor) {
        if (old.meta().getOrDefault("dimensions", "").contains("|" + env.name() + "|")) {
            return CompletableFuture.completedFuture(old);
        }
        IslandData next = old.copy();
        return sky.chunks.requireFree(next.area()).thenCompose(v -> sky.placement.paste(next, world))
                .thenCompose(v -> sky.repo.save(old, next, actor, Kind.PORTAL));
    }

    CompletableFuture<Boolean> dimension(Player player, Island island, World.Environment env) {
        World world = sky.worldDirectory.byEnvironment(env);
        String fromKey = sky.worldDirectory.canonicalKey(player.getWorld());
        String toKey = sky.worldDirectory.canonicalKey(world);
        if (fromKey == null || toKey == null) return CompletableFuture.failedFuture(new SkyProblem("errors.world"));
        UUID actor = player.getUniqueId();
        boolean bypass = sky.presence.bypass(player);
        return sky.repo.withIslandLock(island.id(), () -> sky.repo.load(island.id()).thenCompose(old -> {
            if (!bypass && !sky.flags.allowed(old, fromKey, actor, "portal")) throw new SkyProblem("errors.portal");
            if (!bypass && !sky.enter(old, toKey, actor)) throw new SkyProblem("errors.locked");
            return prepareDimension(old, world, env, actor);
        })).thenCompose(data -> teleport(player, data, sky.placement.spawn(data.view(), world), false,
                canBypass -> canBypass || sky.flags.allowed(data, fromKey, actor, "portal")));
    }
}

package com.aether.sky.app.runtime;

import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.blueprint.BlueprintPlacement;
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
        boolean allows(IslandData data, boolean bypass);
    }

    CompletableFuture<Boolean> teleport(
            Player player, IslandData data, Location target, boolean warmup, Eligibility eligible
    ) {
        UUID actor = player.getUniqueId();
        boolean bypass = sky.presence.bypass(player);
        String targetWorldKey = sky.worldDirectory.canonicalKey(target.getWorld());
        if (targetWorldKey == null) throw new SkyProblem("errors.world");
        if (!bypass && !sky.enter(data, targetWorldKey, actor)) throw new SkyProblem("errors.locked");
        var options = warmup ? new SafeTeleportService.Options(16, sky.config.teleport().warmupTicks(), sky.config.teleport().platform())
                : SafeTeleportService.Options.IMMEDIATE;
        return sky.teleports.teleport(player, target, options, pos -> {
            var latest = sky.repo.active(data.id());
            if (latest == null) throw new SkyProblem("errors.stale");
            String posKey = sky.worldDirectory.canonicalKey(pos.getWorld());
            if (posKey == null) return false;
            boolean canBypass = sky.presence.bypass(player);
            if (!canBypass && !sky.enter(latest, posKey, actor)) {
                throw new SkyProblem("errors.locked");
            }
            return latest.area().contains(pos.getBlockX(), pos.getBlockZ()) && eligible.allows(latest, canBypass);
        });
    }

    public CompletableFuture<Boolean> home(Player player, IslandData data, String name, boolean warmup) {
        UUID actor = player.getUniqueId();
        String key = name.isBlank() ? data.meta().getOrDefault("primary", "main") : name;
        var home = data.homes().get(key);
        if (home == null) throw new SkyProblem("errors.unknown-home", key);
        Location target = home.location(sky);
        String targetWorldKey = sky.worldDirectory.canonicalKey(target.getWorld());
        if (targetWorldKey == null) throw new SkyProblem("errors.world");
        boolean memberTrip = !name.isBlank() || data.members().containsKey(actor);
        if (!sky.flags.canUseHome(data, key, targetWorldKey, actor, memberTrip, sky.presence.bypass(player))) {
            throw new SkyProblem("errors.return");
        }
        return teleport(player, data, target, warmup, (latest, bypass) -> home.equals(latest.homes().get(key))
                && sky.flags.canUseHome(latest, key, targetWorldKey, actor, memberTrip, bypass));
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
            if (old.meta().getOrDefault("dimensions", "").contains("|" + env.name() + "|")) {
                return CompletableFuture.completedFuture(old);
            }
            IslandData next = old.copy();
            return sky.placement.paste(next, world)
                    .thenCompose(v -> sky.repo.save(old, next, actor, Kind.PORTAL));
        })).thenCompose(data -> teleport(player, data, BlueprintPlacement.anchor(data.view(), world), false,
                (latest, canBypass) -> canBypass || sky.flags.allowed(latest, fromKey, actor, "portal")));
    }
}

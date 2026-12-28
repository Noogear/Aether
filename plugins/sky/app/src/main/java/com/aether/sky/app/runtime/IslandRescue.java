package com.aether.sky.app.runtime;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.IslandEffects.Cue;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class IslandRescue {
    private final SkyRuntime sky;
    private final KeyedCoalescer.SingleFlight<UUID> rescuing = new KeyedCoalescer.SingleFlight<>();

    IslandRescue(SkyRuntime sky) { this.sky = sky; }

    void run(Player player, @Nullable UUID previous, boolean falling, @Nullable PlayerPresenceState state) {
        UUID id = player.getUniqueId();
        if (rescuing.busy(id)) return;
        var policy = sky.config.teleport().rescue();
        var point = falling || state == null ? null : state.previous(player.getLocation(), previous);
        rescuing.run(id, () -> point == null ? rescueTarget(player, previous, falling, policy)
                : rebound(player, point, previous)).whenComplete((ok, error) -> {
            if (error != null) sky.feedback.failure(player, error);
            else if (Boolean.TRUE.equals(ok) && falling) {
                sky.config.effects().play(sky.plugin, player, Cue.RESCUE);
                if (policy.damage() <= 0) return;
                sky.plugin.scheduler().runOnEntity(player, () -> {
                    if (sky.presence.current(player)) player.damage(policy.damage());
                }, null);
            }
        });
    }

    private CompletableFuture<Boolean> rescueTarget(Player player, @Nullable UUID previous, boolean falling,
                                                     com.aether.sky.app.config.SkyConfig.Rescue policy) {
        Island own = sky.member(player.getUniqueId());
        UUID ownId = own == null ? null : own.id();
        UUID current = previous != null && sky.repo.directory.active(previous) ? previous : null;
        UUID target = falling ? policy.destination(current, ownId) : current == null ? ownId : current;
        Island island = target == null ? null : sky.island(target);
        if (island == null || !sky.repo.directory.active(island.id())) return sky.spawn.teleport(player);
        return returnHome(player, island, falling);
    }

    private CompletableFuture<Boolean> rebound(Player player, Location pos, @Nullable UUID previous) {
        UUID actor = player.getUniqueId();
        var dim = sky.worldDirectory.find(pos.getWorld());
        return sky.teleports.teleport(player, pos, SafeTeleportService.Options.COLUMN, (x, y, z) -> {
            if (dim == null || !sky.ready()) return false;
            if (previous == null) return sky.config.worlds().spawn().contains(dim.key(), x, z);
            var entry = sky.gate.active(x, z);
            return entry != null && entry.id().equals(previous) && entry.access().mayEnter(dim.index(), actor);
        }).thenCompose(ok -> {
            if (ok) return CompletableFuture.completedFuture(true);
            var island = previous == null ? null : sky.island(previous);
            return island == null ? sky.spawn.teleport(player) : returnHome(player, island, false);
        });
    }

    private CompletableFuture<Boolean> returnHome(Player player, Island island, boolean falling) {
        java.util.function.Supplier<CompletableFuture<Boolean>> home = () -> sky.repo.load(island.id())
                .thenCompose(data -> sky.travel.home(player, data, "", false)).thenApply(IslandRescue::requireReturned);
        var trip = falling ? sky.spend(player.getUniqueId(), null, sky.payments.preview(sky.config.costs().rescueMinor()),
                "rescue", home) : home.get();
        return trip.exceptionallyCompose(error -> {
            var safety = sky.spawn.teleport(player);
            sky.feedback.failure(player, error);
            return safety;
        });
    }

    private static boolean requireReturned(boolean ok) {
        if (!ok) throw new SkyProblem("errors.return");
        return true;
    }

}

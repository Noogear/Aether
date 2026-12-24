package com.aether.sky.app;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyChangeEvent.Kind;
import com.aether.sky.domain.IslandStatus;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class SkyLifecycle {
    private final SkyRuntime sky;
    final Set<UUID> frozen = ConcurrentHashMap.newKeySet();

    SkyLifecycle(SkyRuntime sky) { this.sky = sky; }

    CompletableFuture<IslandData> create(Player player, String key) {
        var actor = player.getUniqueId();
        var blueprint = sky.blueprints.blueprint(key);
        String name = player.getName();
        sky.blueprints.stop(player);
        return sky.repo.players.run(actor, () -> {
            if (sky.member(actor) != null) throw new SkyProblem("errors.already");
            sky.blueprints.check(player, blueprint, false);
            return sky.spend(actor, null, blueprint.priceMinor(), "create", () ->
                    sky.storage().writeAsync(s -> {
                        UUID id = sky.repo.store.reserve(s, actor, name, blueprint.id(), sky.flags);
                        return sky.repo.required(s, id);
                    }).thenCompose(data -> sky.repo.locked(data.id, () -> activate(data, blueprint, Kind.CREATE)
                            .exceptionallyCompose(error -> abandon(data).thenCompose(v -> CompletableFuture.failedFuture(error))))))
                    .thenCompose(data -> progress(blueprint, false, data));
        }).thenApply(data -> {
            created(player, blueprint, data);
            return data;
        });
    }

    private CompletableFuture<IslandData> activate(IslandData before, Blueprint blueprint, Kind kind) {
        var next = before.copy();
        next.homes.clear();
        next.meta.remove("primary");
        next.meta.remove("dimensions");
        next.meta.remove("rollback");
        next.meta.remove("restore_from");
        next.blueprint = blueprint.id();
        next.transition(IslandStatus.ACTIVE);
        return sky.blueprints.paste(next, sky.world(World.Environment.NORMAL))
                .thenCompose(v -> sky.repo.save(before, next, next.owner, kind));
    }

    private CompletableFuture<IslandData> progress(Blueprint blueprint, boolean reset, IslandData data) {
        var costs = sky.config.costs();
        long until = System.currentTimeMillis() + (reset ? costs.resetCooldown() : costs.createCooldown()) * 1000L;
        return sky.players.store.mutateAsync(data.owner, data.name,
                old -> old.progress(old.progress().record(blueprint.id(), reset, until)))
                .thenCompose(updated -> sky.players.store.flushAsync()).handle((count, error) -> {
                    if (error != null) sky.log(error);
                    return data;
                });
    }

    private void created(Player player, Blueprint blueprint, IslandData data) {
        sky.plugin.scheduler().runGlobal(() -> {
            for (String command : blueprint.commands()) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command.replace("{player}", player.getName()).replace("{island}", data.id.toString()));
            }
        });
        home(player, data, "main", false).thenAccept(ok -> {
            if (!ok) player.sendMessage(sky.commands.link(player, sky.text(player, "retry"), "go", ""));
            else player.sendMessage(sky.commands.link(player, sky.text(player, "home"), "go", "").append(sky.commands.link(player, sky.text(player, "invite-more"), "invite", ""))
                    .append(sky.commands.link(player, sky.text(player, "manage"), "menu", "")));
        }).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    CompletableFuture<Void> snapshot(UUID id, UUID actor) {
        return exclusive(id, () -> owner(id, actor).thenCompose(sky.snapshots::capture)
                .thenCompose(name -> sky.snapshots.prune(id)));
    }

    long resetCost(Blueprint blueprint) {
        return Math.addExact(blueprint.priceMinor(), sky.config.costs().resetMinor());
    }

    CompletableFuture<IslandData> reset(Player player, Island island, Blueprint blueprint) {
        UUID actor = player.getUniqueId();
        return sky.repo.players.run(actor, () -> {
            sky.blueprints.check(player, blueprint, true);
            long cost = resetCost(blueprint);
            return exclusive(island.id(), () -> owner(island.id(), actor).thenCompose(old ->
                    sky.spend(actor, island.id(), cost, "reset", () -> replace(old, actor, Kind.RESET, blueprint, null))))
                    .thenCompose(data -> progress(blueprint, true, data));
        }).thenApply(data -> {
            created(player, blueprint, data);
            return data;
        });
    }

    CompletableFuture<IslandData> delete(UUID id, UUID actor) {
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> replace(old, actor, Kind.DELETE, null, null)));
    }

    CompletableFuture<IslandData> rollback(UUID id, UUID actor, String name) {
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> sky.snapshots.prepare(old.view(), name)
                .thenCompose(plan -> replace(old, actor, Kind.RESTORE, null, plan))));
    }

    private CompletableFuture<IslandData> owner(UUID id, UUID actor) {
        return sky.repo.load(id).thenApply(data -> {
            if (!data.owner.equals(actor)) throw new SkyProblem("errors.owner");
            return data;
        });
    }

    private <T> CompletableFuture<T> exclusive(UUID id, Supplier<CompletableFuture<T>> action) {
        return sky.repo.locked(id, () -> {
            frozen.add(id);
            return CompletableFuture.completedFuture(id).thenCompose(ignored -> action.get()).whenComplete((data, ex) -> frozen.remove(id));
        });
    }

    private CompletableFuture<IslandData> replace(IslandData old, UUID actor, Kind kind, @Nullable Blueprint blueprint,
                                                   IslandSnapshots.@Nullable Plan plan) {
        return sky.snapshots.capture(old).thenCompose(snapshot -> sky.presence.evictAll(old.id).thenCompose(ignored -> {
            var pending = old.copy();
            pending.meta.put("rollback", snapshot);
            pending.transition(IslandStatus.CREATING);
            return sky.repo.save(old, pending, actor, null);
        })).thenCompose(pending -> sky.journal.clear(old.view()).thenCompose(v -> switch (kind) {
            case DELETE -> softDelete(pending, actor);
            case RESTORE -> finishRestore(pending, java.util.Objects.requireNonNull(plan));
            case RESET -> activate(pending, java.util.Objects.requireNonNull(blueprint), kind);
            default -> throw new IllegalArgumentException(kind.name());
        }).exceptionallyCompose(error -> reverse(pending).thenCompose(v -> CompletableFuture.failedFuture(error))))
                .thenCompose(result -> sky.snapshots.prune(old.id).thenApply(v -> result));
    }

    private CompletableFuture<IslandData> softDelete(IslandData pending, UUID actor) {
        var next = pending.copy();
        next.transition(IslandStatus.SOFT_DELETED);
        return sky.repo.save(pending, next, actor, Kind.DELETE);
    }

    CompletableFuture<IslandData> undelete(UUID id) {
        return exclusive(id, () -> sky.storage().readAsync(s -> sky.repo.required(s, id)).thenCompose(old -> {
            if (old.status != IslandStatus.SOFT_DELETED) throw new SkyProblem("errors.undelete");
            return sky.snapshots.prepare(old.view(), old.meta.get("rollback")).thenCompose(plan -> {
                var pending = old.copy();
                pending.transition(IslandStatus.CREATING);
                return sky.repo.save(old, pending, null, null).thenCompose(saved ->
                        finishRestore(saved, plan).exceptionallyCompose(error -> sky.journal.clear(saved.view())
                                .thenCompose(v -> softDelete(saved, old.owner)).thenCompose(v -> CompletableFuture.failedFuture(error))));
            });
        }));
    }

    private CompletableFuture<IslandData> finishRestore(IslandData pending, IslandSnapshots.Plan plan) {
        var next = pending.copy();
        next.transition(IslandStatus.ACTIVE);
        next.meta.remove("rollback");
        return sky.snapshots.restore(next, plan).thenCompose(v -> sky.repo.save(pending, next, null, Kind.RESTORE));
    }

    private CompletableFuture<Void> reverse(IslandData pending) {
        String name = pending.meta.get("rollback");
        if (name == null) return abandon(pending);
        return sky.snapshots.prepare(pending.view(), name).thenCompose(plan ->
                sky.journal.clear(pending.view()).thenCompose(v -> finishRestore(pending, plan))).thenApply(d -> null);
    }

    CompletableFuture<Void> purge(UUID id) {
        return exclusive(id, () -> sky.storage().readAsync(s -> sky.repo.required(s, id)).thenCompose(old -> {
            if (old.status != IslandStatus.SOFT_DELETED) throw new SkyProblem("errors.purge");
            return abandon(old);
        }));
    }

    private CompletableFuture<Void> abandon(IslandData data) {
        if (data.status != IslandStatus.DELETING) {
            var next = data.copy();
            next.transition(IslandStatus.DELETING);
            return sky.repo.save(data, next, null, null).thenCompose(this::abandon);
        }
        return sky.storage().writeVoidAsync(s -> sky.repo.store.recycle(s, data)).thenCompose(v -> {
            sky.flags.templates(data.id).forEach(key -> sky.flags.templateChanged(key, null));
            sky.changed(data.view(), Kind.PURGE);
            return sky.journal.drain();
        });
    }

    CompletableFuture<Void> recover() {
        return sky.storage().readAsync(s -> sky.repo.store.unfinished(s)).thenCompose(ids -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (UUID id : ids) {
                chain = chain.thenCompose(v -> sky.storage().readAsync(s -> sky.repo.required(s, id)))
                        .thenCompose(data -> data.status == IslandStatus.DELETING ? abandon(data) : reverse(data));
            }
            return chain;
        });
    }

    CompletableFuture<Boolean> home(Player player, IslandData data, String name, boolean warmup) {
        UUID actor = player.getUniqueId();
        if (data.members.containsKey(actor) && !sky.flags.allowed(data, actor, "home")) throw new SkyProblem("errors.return");
        String key = name.isBlank() ? data.meta.getOrDefault("primary", "main") : name;
        var home = data.homes.get(key);
        if (home == null) throw new SkyProblem("errors.unknown-home", key);
        Location target = home.location(sky);
        return sky.travel(player, data, target, warmup, () -> true);
    }

    CompletableFuture<Boolean> dimension(Player player, Island island, World.Environment env) {
        World world = sky.world(env);
        return sky.repo.locked(island.id(), () -> sky.repo.load(island.id()).thenCompose(old -> {
            if (!sky.flags.allowed(old, player.getUniqueId(), "portal")) throw new SkyProblem("errors.portal");
            if (old.meta.getOrDefault("dimensions", "").contains("|" + env.name() + "|")) return CompletableFuture.completedFuture(old);
            var next = old.copy();
            return sky.blueprints.paste(next, world).thenCompose(v -> sky.repo.save(old, next, player.getUniqueId(), Kind.PORTAL));
        })).thenCompose(data -> sky.visit(player, data.view(), SkyBlueprints.anchor(data.view(), world)));
    }
}

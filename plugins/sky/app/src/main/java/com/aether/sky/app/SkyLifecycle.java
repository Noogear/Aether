package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.core.registry.AetherRegistry;
import com.aether.sky.api.SkyService.ResetChange;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.IslandStatus;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Function;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class SkyLifecycle {
    final AetherRegistry<Function<Island, @Nullable ResetChange>> resets = AetherRegistry.create("sky_resets");
    private static final Key PROGRESS_HUD = Key.key("aethersky", "lifecycle_progress");
    private final SkyRuntime sky;
    private final HudArbitrator hud;
    final Set<UUID> frozen = ConcurrentHashMap.newKeySet();

    SkyLifecycle(SkyRuntime sky) {
        this.sky = sky;
        hud = sky.plugin.get(HudArbitrator.class);
    }

    CompletableFuture<IslandData> create(Player player, String key) {
        UUID actor = player.getUniqueId();
        Blueprint blueprint = sky.blueprints.blueprint(key);
        String name = player.getName();
        sky.blueprints.stop(player);
        return sky.repo.players.run(actor, () -> {
            if (sky.member(actor) != null) throw new SkyProblem("errors.already");
            sky.blueprints.check(player, blueprint, false);
            hudProgress(player, "progress-paste");
            return sky.payments.purchase(actor, null, blueprint.priceMinor(), blueprint.currency(), "create", delivered ->
                    sky.db().writeAsync(s -> {
                        UUID id = sky.repo.store.reserve(s, actor, name, blueprint.id(), sky.flags, sky.skyWorlds.keys());
                        return sky.repo.required(s, id);
                    }).thenCompose(data -> sky.repo.locked(data.id, () -> activate(data, blueprint, Kind.CREATE, delivered)
                            .exceptionallyCompose(error -> abandon(data).thenCompose(v -> CompletableFuture.failedFuture(error))))))
                    .thenCompose(data -> progress(blueprint, false, data));
        }).whenComplete((data, ex) -> hud.clearActionBar(actor, PROGRESS_HUD)).thenApply(data -> {
            created(player, data);
            return data;
        });
    }

    private void hudProgress(Player player, String key) {
        hud.setActionBar(player.getUniqueId(), PROGRESS_HUD, 70, sky.message(player, key), 10_000L);
    }

    private CompletableFuture<IslandData> activate(IslandData before, Blueprint blueprint, Kind kind, SqlSession.SqlVoidWork delivered) {
        IslandData next = before.copy();
        next.homes.clear();
        next.meta.remove("primary");
        next.meta.remove("dimensions");
        next.meta.remove("rollback");
        next.meta.remove("restore_from");
        next.blueprint = blueprint.id();
        next.transition(IslandStatus.ACTIVE);
        List<ResetChange> changes = kind == Kind.RESET ? resets.values().stream()
                .map(plan -> plan.apply(before.view())).filter(Objects::nonNull).toList() : List.of();
        if (changes.stream().anyMatch(ResetChange::resetSize)) next.area = next.area.resize(sky.mode().grid().initial());
        return sky.blueprints.paste(next, sky.world(World.Environment.NORMAL))
                .thenCompose(v -> sky.repo.save(before, next, next.owner, kind, session -> {
                    for (var change : changes) change.write().execute(session);
                    delivered.execute(session);
                }, () -> changes.forEach(change -> change.publish().run())));
    }

    private CompletableFuture<IslandData> progress(Blueprint blueprint, boolean reset, IslandData data) {
        var costs = sky.config.costs();
        long until = System.currentTimeMillis() + (reset ? costs.resetCooldown() : costs.createCooldown()) * 1000L;
        return sky.storage().players().store.mutateAsync(data.owner, data.name,
                old -> old.progress(old.progress().record(blueprint.id(), reset, until)))
                .handle((updated, error) -> {
                    if (error != null) sky.log(error);
                    return data;
                });
    }

    private void created(Player player, IslandData data) {
        home(player, data, "main", false).thenAccept(ok -> {
            if (!ok) {
                player.sendMessage(sky.commands.link(player, sky.text(player, "retry"), "go", ""));
                return;
            }
            Component links = sky.commands.link(player, sky.text(player, "home"), "go", "")
                    .append(sky.commands.link(player, sky.text(player, "invite-more"), "invite", ""))
                    .append(sky.commands.link(player, sky.text(player, "manage"), "menu", ""));
            player.sendMessage(links);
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
            hudProgress(player, "progress-snapshot");
            return exclusive(island.id(), () -> owner(island.id(), actor).thenCompose(old ->
                    sky.payments.purchase(actor, old.view(), cost, blueprint.currency(), "reset", delivered ->
                            replace(old, actor, Kind.RESET, blueprint, null, player, delivered))))
                    .thenCompose(data -> progress(blueprint, true, data));
        }).whenComplete((data, ex) -> hud.clearActionBar(actor, PROGRESS_HUD)).thenApply(data -> {
            created(player, data);
            return data;
        });
    }

    CompletableFuture<IslandData> delete(UUID id, UUID actor) {
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> replace(old, actor, Kind.DELETE, null, null, null, s -> {})));
    }

    CompletableFuture<IslandData> rollback(UUID id, UUID actor, String name) {
        Player p = Bukkit.getPlayer(actor);
        if (p != null) hudProgress(p, "progress-snapshot");
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> sky.snapshots.prepare(old.view(), name)
                .thenCompose(plan -> replace(old, actor, Kind.RESTORE, null, plan, p, s -> {}))))
                .whenComplete((d, ex) -> hud.clearActionBar(actor, PROGRESS_HUD));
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
            sky.repo.directory.setFrozen(id, true);
            return CompletableFuture.completedFuture(id)
                    .thenCompose(ignored -> action.get())
                    .whenComplete((data, ex) -> {
                        frozen.remove(id);
                        sky.repo.directory.setFrozen(id, false);
                    });
        });
    }

    private CompletableFuture<IslandData> replace(
            IslandData old, UUID actor, Kind kind, @Nullable Blueprint blueprint,
            IslandSnapshots.@Nullable Plan plan, @Nullable Player viewer, SqlSession.SqlVoidWork delivered
    ) {
        return sky.presence.evictAll(old.id)
                .thenCompose(ignored -> sky.snapshots.capture(old))
                .thenCompose(snapshot -> {
                    if (viewer != null) hudProgress(viewer, "progress-clear");
                    IslandData pending = old.copy();
                    pending.meta.put("rollback", snapshot);
                    pending.transition(IslandStatus.MUTATING);
                    return sky.repo.save(old, pending, actor, null);
                }).thenCompose(pending -> sky.storage().journal().clear(old.view()).thenCompose(v -> {
                    if (viewer != null) hudProgress(viewer, "progress-paste");
                    return switch (kind) {
                        case DELETE -> softDelete(pending, actor);
                        case RESTORE -> finishRestore(pending, Objects.requireNonNull(plan));
                        case RESET -> activate(pending, Objects.requireNonNull(blueprint), kind, delivered);
                        default -> throw new IllegalArgumentException(kind.name());
                    };
                }).exceptionallyCompose(error -> reverse(pending).thenCompose(v -> CompletableFuture.failedFuture(error))))
                .thenCompose(result -> sky.snapshots.prune(old.id).exceptionally(sky::log).thenApply(v -> result));
    }

    private CompletableFuture<IslandData> softDelete(IslandData pending, UUID actor) {
        IslandData next = pending.copy();
        next.transition(IslandStatus.SOFT_DELETED);
        return sky.repo.save(pending, next, actor, Kind.DELETE);
    }

    CompletableFuture<IslandData> undelete(UUID id) {
        return exclusive(id, () -> sky.db().readAsync(s -> {
            IslandData old = sky.repo.required(s, id);
            if (old.status != IslandStatus.SOFT_DELETED) throw new SkyProblem("errors.undelete");
            List<UUID> conflicts = sky.repo.store.conflictingMembers(s, id);
            if (!conflicts.isEmpty()) throw new SkyProblem("errors.already");
            return old;
        }).thenCompose(old -> sky.snapshots.prepare(old.view(), old.meta.get("rollback")).thenCompose(plan -> {
            IslandData pending = old.copy();
            pending.transition(IslandStatus.MUTATING);
            return sky.repo.save(old, pending, null, null).thenCompose(saved ->
                    sky.storage().journal().clear(saved.view())
                            .thenCompose(v -> finishRestore(saved, plan))
                            .exceptionallyCompose(error -> sky.storage().journal().clear(saved.view())
                                    .thenCompose(v -> softDelete(saved, old.owner))
                                    .thenCompose(v -> CompletableFuture.failedFuture(error))));
        })));
    }

    private CompletableFuture<IslandData> finishRestore(IslandData pending, IslandSnapshots.Plan plan) {
        IslandData next = pending.copy();
        next.transition(IslandStatus.ACTIVE);
        next.meta.remove("rollback");
        return sky.snapshots.restore(next, plan).thenCompose(v -> sky.repo.save(pending, next, null, Kind.RESTORE));
    }

    private CompletableFuture<Void> reverse(IslandData pending) {
        String name = pending.meta.get("rollback");
        if (name == null) return abandon(pending);
        return sky.snapshots.prepare(pending.view(), name)
                .thenCompose(plan -> sky.storage().journal().clear(pending.view()).thenCompose(v -> finishRestore(pending, plan)))
                .thenApply(d -> null);
    }

    CompletableFuture<Void> purge(UUID id) {
        return exclusive(id, () -> sky.db().readAsync(s -> sky.repo.required(s, id)).thenCompose(old -> {
            if (old.status != IslandStatus.SOFT_DELETED) throw new SkyProblem("errors.purge");
            return abandon(old);
        }));
    }

    private CompletableFuture<Void> abandon(IslandData data) {
        if (data.status != IslandStatus.DELETING) {
            IslandData next = data.copy();
            next.transition(IslandStatus.DELETING);
            return sky.repo.save(data, next, null, null).thenCompose(this::abandon);
        }
        return sky.storage().journal().flushAll()
                .thenRun(() -> sky.storage().journal().evict(data.id))
                .thenCompose(v -> sky.db().writeVoidAsync(s -> sky.repo.store.recycle(s, data)))
                .thenCompose(v -> sky.snapshots.deleteAll(data.id))
                .thenRun(() -> {
                    sky.flags.templates(data.id).forEach(key -> sky.flags.templateChanged(key, null));
                    sky.changed(data.view(), Kind.PURGE);
                });
    }

    CompletableFuture<Void> recover() {
        return sky.db().readAsync(s -> sky.repo.store.unfinished(s)).thenCompose(ids -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (UUID id : ids) {
                chain = chain.thenCompose(v -> recoverOne(id));
            }
            return chain;
        });
    }

    private CompletableFuture<Void> recoverOne(UUID id) {
        return sky.db().readAsync(s -> sky.repo.required(s, id))
                .thenCompose(data -> data.status == IslandStatus.DELETING ? abandon(data) : reverse(data))
                .exceptionallyCompose(ex -> sky.db().writeVoidAsync(s -> s.update(
                        "UPDATE " + sky.storage().tables().islands + " SET status=? WHERE id=?",
                        p -> p.setString(1, IslandStatus.QUARANTINED.name()).setString(2, id.toString())))
                        .thenRun(() -> sky.plugin.getSLF4JLogger().error("Quarantined island {} after recovery failure", id, ex)));
    }

    CompletableFuture<Boolean> travel(
            Player player, IslandData data, Location target, boolean warmup, BooleanSupplier eligible
    ) {
        UUID actor = player.getUniqueId();
        boolean bypass = sky.presence.bypass(player);
        String targetWorldKey = sky.skyWorlds.canonicalKey(target.getWorld());
        if (targetWorldKey == null) throw new SkyProblem("errors.world");
        if (!bypass && !sky.enter(data, targetWorldKey, actor)) throw new SkyProblem("errors.locked");
        var options = warmup ? new SafeTeleportService.Options(16, sky.config.warmupTicks(), sky.config.teleport().platform())
                : SafeTeleportService.Options.IMMEDIATE;
        return sky.teleports.teleport(player, target, options, pos -> {
            var latest = sky.repo.cached(data.id);
            if (latest == null || frozen.contains(data.id)) throw new SkyProblem("errors.stale");
            String posKey = sky.skyWorlds.canonicalKey(pos.getWorld());
            if (posKey == null) return false;
            if (!sky.presence.bypass(player) && !sky.enter(latest, posKey, actor)) {
                throw new SkyProblem("errors.locked");
            }
            return data.area.contains(pos.getBlockX(), pos.getBlockZ()) && eligible.getAsBoolean();
        });
    }

    CompletableFuture<Boolean> home(Player player, IslandData data, String name, boolean warmup) {
        UUID actor = player.getUniqueId();
        String key = name.isBlank() ? data.meta.getOrDefault("primary", "main") : name;
        var home = data.homes.get(key);
        if (home == null) throw new SkyProblem("errors.unknown-home", key);
        Location target = home.location(sky);
        String targetWorldKey = sky.skyWorlds.canonicalKey(target.getWorld());
        if (targetWorldKey == null) throw new SkyProblem("errors.world");
        boolean memberTrip = !name.isBlank() || data.members.containsKey(actor);
        if (!data.canUseHome(key, targetWorldKey, actor, memberTrip, sky.presence.bypass(player), sky.flags)) {
            throw new SkyProblem("errors.return");
        }
        return travel(player, data, target, warmup, () -> {
            var latest = sky.repo.cached(data.id);
            return latest != null && home.equals(latest.homes.get(key))
                    && latest.canUseHome(key, targetWorldKey, actor, memberTrip, sky.presence.bypass(player), sky.flags);
        });
    }

    CompletableFuture<Boolean> dimension(Player player, Island island, World.Environment env) {
        World world = sky.world(env);
        String fromKey = sky.skyWorlds.canonicalKey(player.getWorld());
        String toKey = sky.skyWorlds.canonicalKey(world);
        if (fromKey == null || toKey == null) return CompletableFuture.failedFuture(new SkyProblem("errors.world"));
        UUID actor = player.getUniqueId();
        boolean bypass = sky.presence.bypass(player);
        return sky.repo.locked(island.id(), () -> sky.repo.load(island.id()).thenCompose(old -> {
            if (!bypass && !sky.flags.allowed(old, fromKey, actor, "portal")) throw new SkyProblem("errors.portal");
            if (!bypass && !sky.enter(old, toKey, actor)) throw new SkyProblem("errors.locked");
            if (old.meta.getOrDefault("dimensions", "").contains("|" + env.name() + "|")) {
                return CompletableFuture.completedFuture(old);
            }
            IslandData next = old.copy();
            return sky.blueprints.paste(next, world)
                    .thenCompose(v -> sky.repo.save(old, next, actor, Kind.PORTAL));
        })).thenCompose(data -> travel(player, data, SkyBlueprints.anchor(data.view(), world), false, () -> {
            var latest = sky.repo.cached(data.id);
            return latest != null && (sky.presence.bypass(player) || sky.flags.allowed(latest, fromKey, actor, "portal"));
        }));
    }
}

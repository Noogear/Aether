package com.aether.sky.app.runtime;

import com.aether.core.db.SqlSession;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService.ResetChange;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.snapshot.SnapshotPlan;
import com.aether.sky.domain.IslandStatus;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/** Coordinates island creation, reset and deletion. */
public final class IslandLifecycle {
    final AetherRegistry<Function<Island, @Nullable ResetChange>> resets = AetherRegistry.create("sky_resets");
    private static final Key PROGRESS_HUD = Key.key("aethersky", "lifecycle_progress");
    private final SkyRuntime sky;
    private final HudArbitrator hud;
    private final SessionRegistry sessions;

    IslandLifecycle(SkyRuntime sky) {
        this.sky = sky;
        sessions = sky.plugin.get(SessionRegistry.class);
        hud = sky.plugin.get(HudArbitrator.class);
    }

    /** Blueprint and price presented before committing an island change. */
    public record Quote(Blueprint blueprint, CurrencyId currency, long amount) {}

    public Quote quote(String id, boolean reset) {
        Blueprint blueprint = sky.blueprints.require(id);
        var pricing = blueprint.pricing();
        var currency = pricing.currency() == null ? sky.currency() : pricing.currency();
        long amount = reset ? Math.addExact(pricing.priceMinor(), sky.config.costs().resetMinor()) : pricing.priceMinor();
        return new Quote(blueprint, currency, amount);
    }

    private void validate(Player player, Quote expected, boolean reset) {
        if (!expected.equals(quote(expected.blueprint().id(), reset))) throw new SkyProblem("errors.stale");
        Blueprint blueprint = expected.blueprint();
        var progress = sky.storage().players().current(player).progress();
        if (!blueprint.permission().isEmpty() && !player.hasPermission(blueprint.permission())) throw new SkyProblem("errors.unlock");
        int maxUses = blueprint.pricing().maxUses();
        if (maxUses > 0 && progress.used(blueprint.id()) >= maxUses) throw new SkyProblem("errors.uses");
        long remaining = (reset ? progress.resetUntil() : progress.createUntil()) - System.currentTimeMillis();
        if (remaining > 0) throw new SkyProblem("errors.cooldown", (1 + remaining / 1000));
    }

    public CompletableFuture<IslandData> create(Player player, Quote quote) {
        var blueprint = quote.blueprint();
        UUID actor = player.getUniqueId();
        String name = player.getName();
        sky.blueprintEditor.stop(player);
        var display = hud.openActionBar(sessions.findOnline(player), PROGRESS_HUD, 70);
        return sky.repo.withPlayerLock(actor, () -> {
            if (sky.member(actor) != null) throw new SkyProblem("errors.already");
            validate(player, quote, false);
            return sky.db().readAsync(s -> sky.repo.store.hasLockedMembership(s, actor)).thenCompose(locked -> {
                if (locked) throw new SkyProblem("errors.already");
                display.show(sky.message("progress-paste"), 10_000L);
                return sky.payments.purchase(actor, null, quote.amount(), quote.currency(), "create", delivered ->
                        sky.db().writeAsync(s -> {
                            UUID id = sky.repo.store.reserve(s, actor, name, blueprint.id(), sky.flags, sky.worldDirectory.keys());
                            return sky.repo.required(s, id);
                        }).thenCompose(data -> sky.repo.withIslandLock(data.id(), () -> activate(data, blueprint, Kind.CREATE, delivered)
                                .exceptionallyCompose(error -> abandon(data, null, false)
                                        .thenCompose(v -> CompletableFuture.failedFuture(error))))));
            }).thenCompose(data -> progress(blueprint, false, data));
        }).whenComplete((data, ex) -> display.close()).thenApply(data -> {
            created(player, data);
            return data;
        });
    }

    private CompletableFuture<IslandData> activate(IslandData before, Blueprint blueprint, Kind kind, SqlSession.SqlVoidWork delivered) {
        IslandData next = before.copy();
        next.homes().clear();
        next.meta().remove("primary");
        next.meta().remove("dimensions");
        next.meta().remove("rollback");
        next.meta().remove("restore_from");
        next.setBlueprint(blueprint.id());
        next.transition(IslandStatus.ACTIVE);
        List<ResetChange> changes = kind == Kind.RESET ? resets.values().stream()
                .map(plan -> plan.apply(before.view())).filter(Objects::nonNull).toList() : List.of();
        if (changes.stream().anyMatch(ResetChange::resetSize)) next.resize(next.area().resize(sky.mode().grid().initial()));
        return sky.placement.paste(next, sky.worldDirectory.byEnvironment(World.Environment.NORMAL))
                .thenCompose(v -> sky.repo.save(before, next, next.owner(), kind, session -> {
                    for (var change : changes) change.write().execute(session);
                    delivered.execute(session);
                }, () -> changes.forEach(change -> change.publish().run())));
    }

    private CompletableFuture<IslandData> progress(Blueprint blueprint, boolean reset, IslandData data) {
        var costs = sky.config.costs();
        long until = System.currentTimeMillis() + (reset ? costs.resetCooldown() : costs.createCooldown()) * 1000L;
        return sky.storage().players().store.mutateAsync(data.owner(), data.name(),
                old -> old.progress(old.progress().record(blueprint.id(), reset, until)))
                .handle((updated, error) -> {
                    if (error != null) sky.log(error);
                    return data;
                });
    }

    private void created(Player player, IslandData data) {
        sky.travel.home(player, data, "main", false).thenAccept(ok -> {
            if (!ok) {
                player.sendMessage(sky.feedback.link(sky.message("retry"), "go", ""));
                return;
            }
            Component links = sky.feedback.link(sky.message("home"), "go", "")
                    .append(sky.feedback.link(sky.message("invite-more"), "invite", ""))
                    .append(sky.feedback.link(sky.message("manage"), "menu", ""));
            player.sendMessage(links);
        }).exceptionally(ex -> sky.feedback.failure(player, ex));
    }

    public CompletableFuture<Void> snapshot(UUID id, UUID actor) {
        return exclusive(id, () -> owner(id, actor).thenCompose(sky.snapshots::capture)
                .thenCompose(name -> sky.snapshots.prune(id, null)));
    }

    public CompletableFuture<IslandData> reset(Player player, Island island, Quote quote) {
        var blueprint = quote.blueprint();
        UUID actor = player.getUniqueId();
        var display = hud.openActionBar(sessions.findOnline(player), PROGRESS_HUD, 70);
        return sky.repo.withPlayerLock(actor, () -> {
            validate(player, quote, true);
            display.show(sky.message("progress-snapshot"), 10_000L);
            return sky.repo.withIslandLock(island.id(), () -> owner(island.id(), actor).thenCompose(old ->
                    sky.payments.purchase(actor, old.view(), quote.amount(), quote.currency(), "reset", delivered ->
                            freeze(island.id(), () -> replace(old, actor, Kind.RESET, blueprint, null, display, delivered)))))
                    .thenCompose(data -> progress(blueprint, true, data));
        }).whenComplete((data, ex) -> display.close()).thenApply(data -> {
            created(player, data);
            return data;
        });
    }

    public CompletableFuture<IslandData> delete(UUID id, UUID actor) {
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> replace(old, actor, Kind.DELETE, null, null, null, s -> {})));
    }

    public CompletableFuture<IslandData> rollback(UUID id, UUID actor, String name) {
        var display = hud.openActionBar(sessions.find(actor), PROGRESS_HUD, 70);
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> {
            display.show(sky.message("progress-snapshot"), 10_000L);
            return sky.snapshots.prepare(old.view(), name)
                    .thenCompose(plan -> replace(old, actor, Kind.RESTORE, null, plan, display, s -> {}));
        })).whenComplete((d, ex) -> display.close());
    }

    private CompletableFuture<IslandData> owner(UUID id, UUID actor) {
        return sky.repo.load(id).thenApply(data -> {
            if (!data.owner().equals(actor)) throw new SkyProblem("errors.owner");
            return data;
        });
    }

    private <T> CompletableFuture<T> exclusive(UUID id, Supplier<CompletableFuture<T>> action) {
        return sky.repo.withIslandLock(id, () -> freeze(id, action));
    }

    private <T> CompletableFuture<T> freeze(UUID id, Supplier<CompletableFuture<T>> action) {
        sky.repo.directory.setFrozen(id, true);
        return CompletableFuture.completedFuture(id)
                .thenCompose(ignored -> action.get())
                .whenComplete((data, ex) -> sky.repo.directory.setFrozen(id, false));
    }

    private CompletableFuture<IslandData> replace(
            IslandData old, UUID actor, Kind kind, @Nullable Blueprint blueprint,
            @Nullable SnapshotPlan plan, HudArbitrator.@Nullable ActionBar display, SqlSession.SqlVoidWork delivered
    ) {
        return sky.presence.evictAll(old.id())
                .thenCompose(ignored -> sky.snapshots.capture(old))
                .thenCompose(snapshot -> {
                    if (display != null) display.show(sky.message("progress-clear"), 10_000L);
                    IslandData pending = old.copy();
                    pending.meta().put("rollback", snapshot);
                    pending.transition(IslandStatus.MUTATING);
                    return sky.repo.save(old, pending, actor, null);
                }).thenCompose(pending -> sky.storage().cleaner().clearIsland(old.view()).thenCompose(v -> {
                    if (display != null) display.show(sky.message("progress-paste"), 10_000L);
                    return switch (kind) {
                        case DELETE -> softDelete(pending, actor, true);
                        case RESTORE -> finishRestore(pending, Objects.requireNonNull(plan), actor, true);
                        case RESET -> activate(pending, Objects.requireNonNull(blueprint), kind, delivered);
                        default -> throw new IllegalArgumentException(kind.name());
                    };
                }).exceptionallyCompose(error -> reverse(pending).thenCompose(v -> CompletableFuture.failedFuture(error))))
                .thenCompose(result -> sky.snapshots.prune(old.id(), result.meta().get("rollback"))
                        .exceptionally(sky::log).thenApply(v -> result));
    }

    private CompletableFuture<IslandData> softDelete(IslandData pending, @Nullable UUID actor, boolean notify) {
        IslandData next = pending.copy();
        next.transition(IslandStatus.SOFT_DELETED);
        return sky.repo.save(pending, next, notify ? actor : null, notify ? Kind.DELETE : null);
    }

    public CompletableFuture<IslandData> undelete(UUID id, @Nullable UUID actor) {
        return exclusive(id, () -> sky.db().readAsync(s -> {
            IslandData old = sky.repo.required(s, id);
            if (old.status() != IslandStatus.SOFT_DELETED) throw new SkyProblem("errors.undelete");
            if (!sky.repo.store.conflictingMembers(s, id).isEmpty()) throw new SkyProblem("errors.already");
            return old;
        }).thenCompose(old -> sky.snapshots.prepare(old.view(), old.meta().get("rollback")).thenCompose(plan -> {
            IslandData pending = old.copy();
            pending.transition(IslandStatus.MUTATING);
            return sky.repo.save(old, pending, null, null)
                    .exceptionallyCompose(ex -> translateMemberConflict(id, ex))
                    .thenCompose(saved -> sky.presence.evictInArea(saved.area())
                            .thenCompose(v -> sky.storage().cleaner().clearIsland(saved.view()))
                            .thenCompose(v -> finishRestore(saved, plan, actor, true))
                            .exceptionallyCompose(error -> sky.storage().cleaner().clearIsland(saved.view())
                                    .thenCompose(v -> softDelete(saved, null, false))
                                    .thenCompose(v -> CompletableFuture.failedFuture(error))));
        })));
    }

    private CompletableFuture<IslandData> translateMemberConflict(UUID id, Throwable ex) {
        return sky.db().readAsync(s -> !sky.repo.store.conflictingMembers(s, id).isEmpty())
                .handle((conflict, ignored) -> Boolean.TRUE.equals(conflict))
                .thenCompose(conflict -> CompletableFuture.failedFuture(conflict ? new SkyProblem("errors.already") : ex));
    }

    public CompletableFuture<IslandData> recoverQuarantined(UUID id, @Nullable UUID actor) {
        return exclusive(id, () -> sky.db().readAsync(s -> {
            IslandData old = sky.repo.required(s, id);
            if (old.status() != IslandStatus.QUARANTINED) throw new SkyProblem("errors.recover");
            return old;
        }).thenCompose(old -> sky.snapshots.prepare(old.view(), old.meta().get("rollback")).thenCompose(plan ->
                sky.presence.evictInArea(old.area())
                        .thenCompose(v -> sky.storage().cleaner().clearIsland(old.view()))
                        .thenCompose(v -> finishRestore(old, plan, actor, true)))));
    }

    private CompletableFuture<IslandData> finishRestore(
            IslandData pending, SnapshotPlan plan, @Nullable UUID actor, boolean notify
    ) {
        IslandData next = pending.copy();
        next.transition(IslandStatus.ACTIVE);
        next.meta().remove("rollback");
        pruneStaleCoops(next);
        return sky.snapshots.restore(next, plan)
                .thenCompose(v -> sky.repo.save(pending, next, notify ? actor : null, notify ? Kind.RESTORE : null))
                .thenApply(saved -> {
                    if (!notify && sky.ready()) sky.presence.refresh(saved.id());
                    return saved;
                });
    }

    private void pruneStaleCoops(IslandData data) {
        if (data.coops().isEmpty()) return;
        long now = System.currentTimeMillis();
        data.coops().entrySet().removeIf(e -> e.getValue().expires() <= now
                || (e.getValue().logout() && sessions.onlinePlayer(e.getKey()) == null));
    }

    private CompletableFuture<Void> reverse(IslandData pending) {
        String name = pending.meta().get("rollback");
        if (name == null) return abandon(pending, null, false);
        return sky.snapshots.prepare(pending.view(), name)
                .thenCompose(plan -> sky.storage().cleaner().clearIsland(pending.view())
                        .thenCompose(v -> finishRestore(pending, plan, null, false)))
                .thenApply(d -> null);
    }

    public CompletableFuture<Void> purge(UUID id, @Nullable UUID actor) {
        return exclusive(id, () -> sky.db().readAsync(s -> sky.repo.required(s, id)).thenCompose(old -> {
            if (old.status() != IslandStatus.SOFT_DELETED
                    && old.status() != IslandStatus.QUARANTINED
                    && old.status() != IslandStatus.DELETING) {
                throw new SkyProblem("errors.purge");
            }
            return abandon(old, actor, true);
        }));
    }

    private CompletableFuture<Void> abandon(IslandData data, @Nullable UUID actor, boolean recordAndNotify) {
        if (data.status() != IslandStatus.DELETING) {
            IslandData next = data.copy();
            next.transition(IslandStatus.DELETING);
            return sky.repo.save(data, next, null, null).thenCompose(saved -> abandon(saved, actor, recordAndNotify));
        }
        return sky.db().writeVoidAsync(s -> sky.repo.store.recycle(s, data, actor, recordAndNotify))
                .thenCompose(v -> sky.snapshots.deleteAll(data.id()))
                .thenRun(() -> {
                    if (recordAndNotify && sky.ready()) sky.changed(null, data.view(), Kind.PURGE, actor);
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
        return sky.db().readAsync(s -> sky.repo.required(s, id)).thenCompose(data -> {
            boolean deleting = data.status() == IslandStatus.DELETING;
            CompletableFuture<Void> task = deleting ? abandon(data, null, true) : reverse(data);
            return task.exceptionallyCompose(ex -> quarantineOrKeepDeleting(id, deleting, ex));
        });
    }

    private CompletableFuture<Void> quarantineOrKeepDeleting(UUID id, boolean wasDeleting, Throwable ex) {
        if (wasDeleting) {
            sky.plugin.getSLF4JLogger().error("Failed to finish retirement for deleting island {}; keeping DELETING", id, ex);
            return CompletableFuture.completedFuture(null);
        }
        String detail = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return sky.db().writeVoidAsync(s -> {
            IslandData current = sky.repo.store.load(s, id);
            if (current == null || current.status() == IslandStatus.DELETING || current.status() == IslandStatus.ACTIVE) {
                return;
            }
            IslandData next = current.copy();
            next.transition(IslandStatus.QUARANTINED);
            sky.repo.store.update(s, current, next);
            sky.repo.store.audit(s, id, null, "QUARANTINE", detail);
        }).thenRun(() -> sky.plugin.getSLF4JLogger().error("Quarantined island {} after recovery failure", id, ex));
    }
}

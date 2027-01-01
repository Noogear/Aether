package com.aether.sky.app.runtime;

import com.aether.core.db.SqlSession;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.AuditLogService.AuditAction;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandStorageParticipant.MutationKind;
import com.aether.sky.api.IslandBankService.Liquidation;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService.ResetChange;
import com.aether.sky.app.blueprint.BlueprintPlacement;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.snapshot.SnapshotPlan;
import com.aether.sky.domain.IslandStatus;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** Coordinates island creation, reset and deletion. */
public final class IslandLifecycle {
    final AetherRegistry<Function<Island, @Nullable ResetChange>> resets = AetherRegistry.create("sky_resets");
    private static final Key PROGRESS_HUD = Key.key("aethersky", "lifecycle_progress");
    private final SkyRuntime sky;
    public final IslandRetirement retirement;
    private final HudArbitrator hud;
    private final SessionRegistry sessions;

    IslandLifecycle(SkyRuntime sky) {
        this.sky = sky;
        retirement = new IslandRetirement(sky);
        sessions = sky.plugin.get(SessionRegistry.class);
        hud = sky.plugin.get(HudArbitrator.class);
    }

    /** Blueprint and price presented before committing an island change. */
    public record Quote(Blueprint blueprint, CurrencyId currency, long amount) {}

    public Quote quote(String id, boolean reset) {
        Blueprint blueprint = sky.blueprints.require(id);
        var pricing = blueprint.pricing();
        var currency = pricing.currency() == null ? sky.currency() : pricing.currency();
        long amount = sky.payments.preview(sky.config.costs().blueprint(pricing.priceMinor(), reset));
        return new Quote(blueprint, currency, amount);
    }

    private void validate(Player player, Quote expected, boolean reset) {
        if (!expected.equals(quote(expected.blueprint().id(), reset))) throw new SkyProblem("errors.stale");
        Blueprint blueprint = expected.blueprint();
        var progress = sky.storage().players().current(player).progress();
        if (!blueprint.unlocked(player)) throw new SkyProblem("errors.unlock");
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
                        allocate(actor, name, actor, blueprint, delivered));
            }).thenCompose(data -> progress(blueprint, false, data));
        }).whenComplete((data, ex) -> display.close()).thenApply(data -> {
            created(player, data);
            return data;
        });
    }

    record Starter(Blueprint blueprint, List<ResetChange> changes, BlueprintPlacement.@Nullable Prepared prepared) {}

    CompletableFuture<IslandData> allocate(UUID owner, String name, @Nullable UUID actor, Blueprint blueprint,
                                            SqlSession.SqlVoidWork delivered) {
        return sky.chunks.reserve(owner, name, blueprint.id()).thenCompose(data ->
                sky.repo.withIslandLock(data.id(), () -> activate(data, actor, new Starter(blueprint, List.of(), null), Kind.CREATE, delivered)
                        .exceptionallyCompose(error -> retirement.abandon(data)
                                .thenCompose(v -> CompletableFuture.failedFuture(error)))));
    }

    CompletableFuture<Starter> prepareReset(IslandData old, Blueprint requested) {
        var changes = resets.values().stream().map(plan -> plan.apply(old.view())).filter(Objects::nonNull).toList();
        var sample = old.copy();
        applySize(sample, changes);
        return sky.placement.preflight(sample, requested, sky.config.worlds().lazy()).thenApply(plan -> new Starter(plan.blueprint(), changes, plan));
    }

    private void applySize(IslandData next, List<ResetChange> changes) {
        if (changes.stream().anyMatch(ResetChange::resetSize)) next.resize(next.area().resize(sky.mode().grid().initial()));
    }

    private CompletableFuture<IslandData> activate(IslandData before, @Nullable UUID actor, Starter starter,
                                                  Kind kind, SqlSession.SqlVoidWork delivered) {
        IslandData next = before.copy();
        next.homes().clear();
        next.meta().remove("primary");
        next.meta().remove("dimensions");
        next.meta().remove("rollback");
        next.meta().remove("restore_from");
        next.setBlueprint(starter.blueprint.id());
        next.transition(IslandStatus.ACTIVE);
        applySize(next, starter.changes);
        return sky.placement.pasteInitial(next, sky.config.worlds().lazy(), starter.prepared)
                .thenRun(() -> sky.coopExpiry.prune(next))
                .thenCompose(v -> sky.repo.save(before, next, actor, kind, session -> {
                    for (var change : starter.changes) change.write().execute(session);
                    delivered.execute(session);
                }, () -> starter.changes.forEach(change -> change.publish().run())))
                .thenApply(saved -> {
                    try {
                        sky.placement.committed(saved, starter.blueprint);
                    } catch (RuntimeException failure) {
                        sky.log(failure);
                    }
                    return saved;
                });
    }

    private CompletableFuture<IslandData> progress(Blueprint blueprint, boolean reset, IslandData data) {
        var costs = sky.config.costs();
        long until = System.currentTimeMillis() + (reset ? costs.resetCooldown() : costs.createCooldown()) * 1000L;
        return sky.storage().players().store.mutateAsync(data.owner(), "",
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
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> capture(old, "", actor))).thenApply(name -> null);
    }

    CompletableFuture<String> capture(IslandData old, String label, @Nullable UUID actor) {
        return sky.snapshots.capture(old, label).thenCompose(name -> {
            sky.audit().recordCustom(old.id(), actor, old.owner(), Key.key("sky", "snapshot_create"), name);
            return sky.snapshots.prune(old.id(), old.meta().get("rollback")).thenApply(v -> name);
        });
    }

    public CompletableFuture<IslandData> reset(Player player, Island island, Quote quote) {
        var blueprint = quote.blueprint();
        UUID actor = player.getUniqueId();
        var display = hud.openActionBar(sessions.findOnline(player), PROGRESS_HUD, 70);
        return sky.repo.withPlayerLock(actor, () -> {
            validate(player, quote, true);
            display.show(sky.message("progress-snapshot"), 10_000L);
            return sky.repo.withIslandLock(island.id(), () -> owner(island.id(), actor).thenCompose(old ->
                    prepareForConfirmation(old, island, blueprint).thenCompose(starter ->
                            sky.plugin.scheduler().supplyOnEntity(player, () -> {
                                var selected = quote(starter.blueprint.id(), true);
                                if (!starter.blueprint.equals(selected.blueprint()) || selected.amount() > quote.amount()
                                        || !selected.currency().equals(quote.currency())) throw new SkyProblem("errors.stale");
                                validate(player, selected, true);
                                return selected;
                            }).thenCompose(actual -> sky.payments.purchase(actor, old.view(), actual.amount(), actual.currency(),
                                    "reset", delivered -> freeze(island.id(), () ->
                                            reset(old, actor, starter, display, delivered))))
                                    .thenCompose(data -> progress(starter.blueprint, true, data)))))
                    .whenComplete((result, error) -> reconcile(island.id()));
        }).whenComplete((data, ex) -> display.close()).thenApply(data -> {
            created(player, data);
            return data;
        });
    }

    private CompletableFuture<Starter> prepareForConfirmation(IslandData old, Island expected, Blueprint blueprint) {
        if (!expected.equals(old.view())) throw new SkyProblem("errors.stale");
        return prepareReset(old, blueprint);
    }

    CompletableFuture<IslandData> reset(IslandData old, @Nullable UUID actor, Starter starter,
                                         HudArbitrator.@Nullable ActionBar display, SqlSession.SqlVoidWork delivered) {
        return mutate(old, actor, display, MutationKind.RESET, () -> true, pending -> activate(pending, actor, starter, Kind.RESET, delivered));
    }

    public CompletableFuture<Void> delete(Island expected, UUID actor, @Nullable Liquidation terms) {
        return exclusive(expected.id(), () -> owner(expected.id(), actor).thenCompose(old -> {
            if (!expected.equals(old.view())) throw new SkyProblem("errors.stale");
            return retirement.quote(old.view()).thenCompose(current -> {
                if (!Objects.equals(terms, current)) throw new SkyProblem("errors.stale");
                return retire(old, actor, false, terms, () -> true);
            });
        }));
    }

    CompletableFuture<Void> retire(IslandData old, @Nullable UUID actor, boolean purge, BooleanSupplier eligible) {
        return retirement.quote(old.view()).thenCompose(terms -> retire(old, actor, purge, terms, eligible));
    }

    private CompletableFuture<Void> retire(IslandData old, @Nullable UUID actor, boolean purge,
                                           @Nullable Liquidation terms, BooleanSupplier eligible) {
        return mutate(old, actor, null, purge ? MutationKind.PURGE : MutationKind.DELETE, eligible, pending -> retirement.stage(pending, actor, purge, terms))
                .thenCompose(retirement::finish);
    }

    public CompletableFuture<IslandData> rollback(UUID id, UUID actor, String name) {
        var display = hud.openActionBar(sessions.find(actor), PROGRESS_HUD, 70);
        return exclusive(id, () -> owner(id, actor).thenCompose(old -> {
            display.show(sky.message("progress-snapshot"), 10_000L);
            return restore(old, name, actor, display);
        })).whenComplete((d, ex) -> display.close());
    }

    CompletableFuture<IslandData> restore(IslandData old, String name, @Nullable UUID actor, HudArbitrator.@Nullable ActionBar display) {
        return sky.snapshots.prepare(old.view(), name)
                .thenCompose(plan -> mutate(old, actor, display, MutationKind.ROLLBACK, () -> true, pending -> finishRestore(pending, plan, actor, true, false)))
                .thenApply(saved -> {
                    sky.audit().recordCustom(saved.id(), actor, saved.owner(), Key.key("sky", "snapshot_restore"), name);
                    return saved;
                });
    }

    private CompletableFuture<IslandData> owner(UUID id, UUID actor) {
        return sky.repo.load(id).thenApply(data -> {
            if (!data.owner().equals(actor)) throw new SkyProblem("errors.owner");
            return data;
        });
    }

    <T> CompletableFuture<T> exclusive(UUID id, Supplier<CompletableFuture<T>> action) {
        return sky.repo.withIslandLock(id, () -> freeze(id, action)).whenComplete((result, error) -> reconcile(id));
    }

    private void reconcile(UUID id) {
        if (sky.ready() && sky.repo.directory.active(id)) sky.coopExpiry.reconcile(id);
    }

    private <T> CompletableFuture<T> freeze(UUID id, Supplier<CompletableFuture<T>> action) {
        sky.repo.directory.setFrozen(id, true);
        return CompletableFuture.completedFuture(id)
                .thenCompose(ignored -> action.get())
                .whenComplete((data, ex) -> sky.repo.directory.setFrozen(id, false));
    }

    private CompletableFuture<IslandData> mutate(IslandData old, @Nullable UUID actor, HudArbitrator.@Nullable ActionBar display,
                                                  MutationKind kind, BooleanSupplier eligible, Function<IslandData, CompletableFuture<IslandData>> commit) {
        return sky.chunks.requireFree(old.area())
                .thenCompose(v -> sky.presence.evictInArea(old.area()))
                .thenCompose(ignored -> sky.storageTransactions.run(old, kind, old.owner(), id -> false, staged ->
                        sky.snapshots.capture(old)
                .thenCompose(snapshot -> {
                    if (!eligible.getAsBoolean()) throw new SkyProblem("errors.stale");
                    if (display != null) display.show(sky.message("progress-clear"), 10_000L);
                    IslandData pending = staged.copy();
                    pending.meta().put("rollback", snapshot);
                    pending.transition(IslandStatus.MUTATING);
                    return sky.repo.save(old, pending, actor, null);
                }).thenCompose(pending -> sky.storage().cleaner().clearIsland(old.view()).thenCompose(v -> {
                    if (display != null) display.show(sky.message("progress-paste"), 10_000L);
                    return commit.apply(pending);
                }).exceptionallyCompose(error -> reverse(pending)
                        .exceptionallyCompose(failed -> quarantineOrKeepDeleting(pending.id(), false, failed))
                        .thenCompose(v -> CompletableFuture.failedFuture(error))))))
                .thenCompose(result -> result.status() != IslandStatus.ACTIVE ? CompletableFuture.completedFuture(result)
                        : sky.snapshots.prune(old.id(), null).exceptionally(sky::log).thenApply(v -> result));
    }

    private CompletableFuture<IslandData> undoUndelete(IslandData pending, boolean pasted, Throwable cause) {
        var cleanup = pasted ? sky.storage().cleaner().clearIsland(pending.view()) : CompletableFuture.completedFuture(null);
        return cleanup.thenCompose(v -> {
            IslandData next = pending.copy();
            next.transition(IslandStatus.SOFT_DELETED);
            return sky.repo.save(pending, next, null, null).thenAccept(ignored -> {});
        }).exceptionallyCompose(error -> {
            cause.addSuppressed(error);
            return quarantineOrKeepDeleting(pending.id(), false, error);
        }).thenCompose(v -> CompletableFuture.failedFuture(cause));
    }

    public CompletableFuture<IslandData> undelete(UUID id, @Nullable UUID actor) {
        return exclusive(id, () -> sky.db().readAsync(s -> {
            IslandData old = sky.repo.required(s, id);
            if (old.status() != IslandStatus.SOFT_DELETED) throw new SkyProblem("errors.undelete");
            if (!sky.repo.store.conflictingMembers(s, id).isEmpty()) throw new SkyProblem("errors.already");
            return old;
        }).thenCompose(old -> sky.snapshots.prepare(old.view(), old.meta().get("rollback")).thenCompose(plan -> {
            return sky.storageTransactions.run(old, MutationKind.UNDELETE, old.owner(), who -> false, staged -> {
                IslandData pending = staged.copy();
                pending.transition(IslandStatus.MUTATING);
                return sky.chunks.requireFree(old.area()).thenCompose(v -> sky.repo.save(old, pending, null, null)
                        .exceptionallyCompose(ex -> translateMemberConflict(id, ex)))
                        .thenCompose(saved -> restoreDeleted(saved, plan, actor));
            });
        })));
    }

    private CompletableFuture<IslandData> restoreDeleted(IslandData saved, SnapshotPlan plan, @Nullable UUID actor) {
        // If evacuation was refused no blocks were pasted, so never start a second clearing pass.
        return sky.storage().cleaner().clearIsland(saved.view())
                .thenApply(v -> saved)
                .exceptionallyCompose(error -> undoUndelete(saved, false, error))
                .thenCompose(data -> CompletableFuture.completedFuture(data)
                        .thenCompose(d -> finishRestore(d, plan, actor, true, false))
                        .exceptionallyCompose(error -> undoUndelete(data, true, error)));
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
        }).thenCompose(old -> sky.storageTransactions.restore(old, true, () ->
                sky.snapshots.prepare(old.view(), old.meta().get("rollback")).thenCompose(plan ->
                        sky.storage().cleaner().clearIsland(old.view())
                                .thenCompose(v -> finishRestore(old, plan, actor, true, true))))));
    }

    private CompletableFuture<IslandData> finishRestore(
            IslandData pending, SnapshotPlan plan, @Nullable UUID actor, boolean notify, boolean reversing
    ) {
        IslandData next = pending.copy();
        next.transition(IslandStatus.ACTIVE);
        next.meta().remove("rollback");
        sky.coopExpiry.prune(next);
        if (reversing) next.meta().remove(com.aether.sky.app.storage.StorageTransactions.MARKER);
        return sky.snapshots.restore(next, plan, sky.storageTransactions)
                .thenCompose(v -> sky.repo.save(pending, next, notify ? actor : null, notify ? Kind.RESTORE : null))
                .thenApply(saved -> {
                    if (!notify && sky.ready()) sky.presence.refresh(saved.id());
                    return saved;
                });
    }

    private CompletableFuture<Void> reverse(IslandData pending) {
        String name = pending.meta().get("rollback");
        if (name == null) return retirement.abandon(pending);
        return sky.snapshots.prepare(pending.view(), name)
                .thenCompose(plan -> sky.storage().cleaner().clearIsland(pending.view())
                        .thenCompose(v -> finishRestore(pending, plan, null, false, true)))
                .thenApply(d -> null);
    }

    public CompletableFuture<Void> purge(Island expected, @Nullable UUID actor) {
        UUID id = expected.id();
        return exclusive(id, () -> sky.db().readAsync(s -> sky.repo.required(s, id)).thenCompose(old -> {
            if (!expected.equals(old.view())) throw new SkyProblem("errors.stale");
            if (old.status() != IslandStatus.SOFT_DELETED
                    && old.status() != IslandStatus.QUARANTINED
                    && old.status() != IslandStatus.DELETING) {
                throw new SkyProblem("errors.purge");
            }
            return retirement.discard(old, actor);
        }));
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
            CompletableFuture<Void> task = deleting ? retirement.finish(data)
                    : sky.storageTransactions.restore(data, false, () -> reverse(data));
            return task.exceptionallyCompose(ex -> quarantineOrKeepDeleting(id, deleting, ex));
        });
    }

    private CompletableFuture<Void> quarantineOrKeepDeleting(UUID id, boolean wasDeleting, Throwable ex) {
        if (wasDeleting) {
            sky.plugin.getSLF4JLogger().error("Failed to finish retirement for deleting island {}; keeping DELETING", id, ex);
            return CompletableFuture.completedFuture(null);
        }
        String detail = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        var repo = sky.repository();
        return sky.db().readAsync(s -> repo.store.load(s, id)).thenCompose(current -> {
            if (current == null || current.status() != IslandStatus.MUTATING && current.status() != IslandStatus.CREATING) {
                return CompletableFuture.completedFuture(null);
            }
            IslandData next = current.copy();
            next.transition(IslandStatus.QUARANTINED);
            return repo.save(current, next, null, null,
                    s -> repo.store.audit(s, id, null, AuditAction.QUARANTINE, detail), () -> {});
        }).thenRun(() -> sky.plugin.getSLF4JLogger().error("Island {} recovery failed", id, ex));
    }
}

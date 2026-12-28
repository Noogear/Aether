package com.aether.sky.app.runtime;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Fee-free operator actions share the player's locks, snapshots, guards and recovery protocol. */
public final class IslandAdministration {
    private final SkyRuntime sky;
    private final IslandLifecycle lifecycle;

    public IslandAdministration(SkyRuntime sky) {
        this.sky = sky;
        lifecycle = sky.lifecycle;
    }

    public CompletableFuture<IslandData> create(UUID owner, String blueprint, @Nullable UUID actor) {
        var starter = blueprint.isBlank() ? sky.mode().blueprints().getFirst() : sky.blueprints.require(blueprint);
        return sky.repo.withPlayerLock(owner, () -> sky.db().readAsync(s -> sky.repo.store.hasLockedMembership(s, owner))
                .thenCompose(locked -> {
                    if (locked || sky.member(owner) != null) throw new SkyProblem("errors.already");
                    return sky.resolvePlayerName(owner);
                }).thenCompose(resolved -> {
                    String name = resolved == null ? owner.toString().substring(0, 8) : resolved;
                    return lifecycle.allocate(owner, name, actor, starter, s -> {});
                }));
    }

    private <T> CompletableFuture<T> locked(Island expected, Function<IslandData, CompletableFuture<T>> operation) {
        return lifecycle.exclusive(expected.id(), () -> sky.repo.load(expected.id()).thenCompose(old -> {
            if (!expected.equals(old.view())) throw new SkyProblem("errors.stale");
            return operation.apply(old);
        }));
    }

    public CompletableFuture<Void> delete(Island expected, boolean hard, @Nullable UUID actor) {
        return locked(expected, old -> lifecycle.retire(old, actor, hard, () -> true));
    }

    public CompletableFuture<IslandData> reset(Island expected, String blueprint, @Nullable UUID actor) {
        var selected = blueprint.isBlank() ? sky.blueprints.forReset(expected.blueprint()) : sky.blueprints.require(blueprint);
        return locked(expected, old -> lifecycle.prepareReset(old, selected).thenCompose(plan ->
                lifecycle.reset(old, actor, plan, null, s -> {})));
    }

    public CompletableFuture<String> snapshot(Island island, String label, @Nullable UUID actor) {
        return locked(island, old -> lifecycle.capture(old, label, actor));
    }

    public CompletableFuture<Void> remove(Island island, String name, @Nullable UUID actor) {
        return locked(island, old -> {
            if (name.equals(old.meta().get("rollback"))) throw new SkyProblem("errors.stale");
            return sky.snapshots.delete(old.id(), name).thenRun(() -> sky.audit().recordCustom(old.id(), actor, old.owner(),
                    Key.key("sky", "snapshot_delete"), name));
        });
    }

    public CompletableFuture<IslandData> restore(Island island, String name, @Nullable UUID actor) {
        return locked(island, old -> lifecycle.restore(old, name, actor, null));
    }

    public CompletableFuture<Void> evacuate(Island island, @Nullable UUID actor) {
        return locked(island, old -> sky.presence.evictInArea(old.area()).thenRun(() ->
                sky.audit().recordCustom(old.id(), actor, old.owner(), Key.key("sky", "evacuate"), old.view().name())));
    }
}

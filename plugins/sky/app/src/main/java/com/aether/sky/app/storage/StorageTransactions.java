package com.aether.sky.app.storage;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.sky.api.IslandStorageParticipant;
import com.aether.sky.api.IslandStorageParticipant.Change;
import com.aether.sky.api.IslandStorageParticipant.LiquidationHandle;
import com.aether.sky.api.IslandStorageParticipant.MutationKind;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/** Runs inside the island lock. Only failures before the durable decision can roll back custody. */
public final class StorageTransactions implements com.aether.sky.api.SkyService.Storage {
    private final BiFunction<UUID, UUID, CompletableFuture<@Nullable Boolean>> decision;

    public StorageTransactions(BiFunction<UUID, UUID, CompletableFuture<@Nullable Boolean>> decision) {
        this.decision = decision;
    }

    @Override public CompletableFuture<@Nullable Boolean> committed(UUID island, UUID operation) {
        return decision.apply(island, operation);
    }

    public static final String MARKER = "$storage_tx";
    private volatile @Nullable IslandStorageParticipant current;
    private final java.util.Map<UUID, IslandStorageParticipant> pinned = new java.util.concurrent.ConcurrentHashMap<>();

    public synchronized Registration bind(IslandStorageParticipant participant) {
        if (current != null) throw new IllegalStateException("Storage participant already bound");
        current = participant;
        return () -> unbind(participant);
    }

    private synchronized void unbind(IslandStorageParticipant participant) {
        if (current == participant) current = null;
    }

    public boolean strip(UUID island, UUID world, int x, int y, int z, long captured) {
        var target = pinned.getOrDefault(island, current);
        return target != null && target.shouldStripRestoredContainer(island, world, x, y, z, captured);
    }

    public CompletableFuture<IslandData> run(IslandData old, MutationKind kind, UUID successor,
                                              Predicate<UUID> trusted, Function<IslandData, CompletableFuture<IslandData>> action) {
        var provider = current;
        if (provider == null) {
            if (old.meta().containsKey(MARKER)) return missing();
            return action.apply(old);
        }
        var participant = provider.capture();
        if (pinned.putIfAbsent(old.id(), participant) != null) throw new IllegalStateException("Island storage busy");
        var handle = new LiquidationHandle(old.id(), UUID.randomUUID());
        var change = new Change(handle, kind, old.owner(), successor, trusted);
        return CompletableFuture.completedFuture(change).thenCompose(participant::beforeIslandClear).thenCompose(v -> {
            var staged = old.copy();
            staged.meta().put(MARKER, handle.operation().toString());
            return CompletableFuture.completedFuture(staged).thenCompose(action)
                    .exceptionallyCompose(failure -> participant.abortLiquidation(handle)
                            .thenCompose(ignored -> CompletableFuture.failedFuture(failure)));
        }).thenCompose(saved -> {
            if (saved.status() == IslandStatus.SETTLING) return CompletableFuture.completedFuture(saved);
            return participant.commitLiquidation(handle).thenApply(v -> saved);
        }).whenComplete((saved, error) -> pinned.remove(old.id(), participant));
    }

    private static <T> CompletableFuture<T> missing() {
        return CompletableFuture.failedFuture(new IllegalStateException("Missing storage participant for pending island change"));
    }

    /** Online reversal aborts custody immediately. At startup the participant reads the saved decision. */
    public <T> CompletableFuture<T> restore(IslandData data, boolean online, java.util.function.Supplier<CompletableFuture<T>> action) {
        String op = data.meta().get(MARKER);
        var provider = current;
        if (provider == null) return op == null ? action.get() : missing();
        var participant = provider.capture();
        if (pinned.putIfAbsent(data.id(), participant) != null) throw new IllegalStateException("Island storage busy");
        return CompletableFuture.completedFuture(data.id()).thenCompose(participant::prepareRecovery)
                .thenCompose(v -> action.get()).thenCompose(saved -> {
                    if (!online || op == null) return CompletableFuture.completedFuture(saved);
                    return participant.abortLiquidation(new LiquidationHandle(data.id(), UUID.fromString(op))).thenApply(v -> saved);
                }).whenComplete((saved, error) -> {
                    pinned.remove(data.id(), participant);
                    participant.finishRecovery(data.id());
                });
    }

    public CompletableFuture<Void> commit(IslandData data) {
        var participant = current;
        String op = data.meta().get(MARKER);
        if (op == null) return CompletableFuture.completedFuture(null);
        if (participant == null) return missing();
        return participant.capture().commitLiquidation(new LiquidationHandle(data.id(), UUID.fromString(op)));
    }
}

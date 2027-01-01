package com.aether.sky.app.repository;

import java.util.concurrent.atomic.LongAdder;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.FlagRegistry;
import com.aether.sky.app.permission.IslandAccessSnapshot;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.domain.CoopExpirations;
import com.aether.sky.domain.IslandStatus;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Serializes island changes and publishes committed revisions to the island directory. */
public final class IslandRepository {
    /** Notifies the runtime only after a revision is durable and visible. */
    @FunctionalInterface
    public interface ChangeListener {
        void changed(Island before, Island after, Kind kind, @Nullable UUID actor);
    }

    public final IslandStore store;
    public final IslandGridDirectory directory;
    private final KeyedCoalescer.SingleFlight<UUID> islands = new KeyedCoalescer.SingleFlight<>();
    private final KeyedCoalescer.SingleFlight<UUID> players = new KeyedCoalescer.SingleFlight<>();
    public final CoopExpirations expires = new CoopExpirations();
    private final Cache<UUID, IslandData> hot;
    private final KeyedCoalescer.Loads<Island, IslandData> loads;
    private final ChangeListener listener;
    private final com.aether.sky.app.storage.StorageTransactions storage;
    private final Logger logger;
    private final LongAdder loadsCompleted = new LongAdder();
    private final LongAdder commitsCompleted = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder commitNanos = new LongAdder();

    /** Lock-free, approximate counters reset with the active world binding. */
    public record Stats(long hot, long loads, long commits, long failures, long meanMicros) {}

    public Stats statistics() {
        long commits = commitsCompleted.sum();
        return new Stats(hot.estimatedSize(), loadsCompleted.sum(), commits, failures.sum(),
                commitNanos.sum() / Math.max(1, commits) / 1000L);
    }

    private final int preload;
    private int writes;
    private @Nullable CompletableFuture<Void> installing;

    public IslandRepository(BackgroundIoExecutor io, Logger logger, ChangeListener listener, IslandStore store,
                            SkyConfig.Storage storageCfg, IslandPermissions flags, com.aether.sky.app.storage.StorageTransactions storage) {
        this.storage = storage;
        this.listener = listener;
        this.logger = logger;
        this.store = store;
        preload = storageCfg.preload() ? storageCfg.hotCacheSize() : 0;
        directory = new IslandGridDirectory(store.grid, flags);
        loads = new KeyedCoalescer.Loads<>(io);
        var builder = Caffeine.newBuilder().maximumSize(storageCfg.hotCacheSize());
        if (!storageCfg.preload()) builder.expireAfterAccess(Duration.ofMinutes(storageCfg.hotCacheMinutes()));
        hot = builder.evictionListener((UUID id, IslandData data, com.github.benmanes.caffeine.cache.RemovalCause cause) ->
                directory.evict(id, data)).build();
    }

    public void start(SqlSession s) {
        store.scanActive(s, preload, (data, full) -> {
            directory.index(data, full);
            data.coops().forEach((player, grant) ->
                    expires.add(new CoopExpirations.Grant(data.id(), player, grant.expires(), grant.logout(), grant.grantedAt())));
            if (full) hot.put(data.id(), data);
        });
        directory.publish();
    }

    public IslandGridDirectory.Index prepare(SqlSession session, IslandPermissions.LiveState policy) {
        return IslandGridDirectory.prepare(policy, add -> store.scanActive(session, 0, (data, _) -> add.accept(data)));
    }

    public CompletableFuture<@Nullable Boolean> storageDecision(UUID island, UUID operation) {
        return store.t.db.readAsync(s -> {
            var data = store.load(s, island);
            if (data == null) return null;
            if (!operation.toString().equals(data.meta().get(com.aether.sky.app.storage.StorageTransactions.MARKER))) return false;
            return switch (data.status()) {
                case ACTIVE, DELETING, SOFT_DELETED -> true;
                default -> null;
            };
        });
    }

    public IslandData required(SqlSession session, UUID id) {
        var data = store.load(session, id);
        if (data == null) throw new SkyProblem("errors.unknown");
        return data;
    }

    public CompletableFuture<IslandData> load(UUID id) {
        return load(directory.entry(id));
    }

    public CompletableFuture<IslandData> load(IslandGridDirectory.@Nullable Entry entry) {
        if (entry == null || entry.phase() == IslandGridDirectory.Phase.MUTATING) {
            return CompletableFuture.failedFuture(new SkyProblem("errors.unavailable"));
        }
        if (entry.hot() != null && hot.getIfPresent(entry.id()) == entry.hot()) {
            return CompletableFuture.completedFuture(entry.hot());
        }
        return loads.async(entry.island(), () -> fetchActive(entry.island()));
    }

    private IslandData fetchActive(Island expected) {
        var current = directory.entry(expected.id());
        if (current == null || current.island() != expected) throw new SkyProblem("errors.stale");
        if (current.hot() != null) return current.hot();
        IslandData loaded = store.t.db.readSnapshot(s -> required(s, expected.id()));
        loadsCompleted.increment();
        if (loaded.status() != IslandStatus.ACTIVE) throw new SkyProblem("errors.unavailable");
        hot.asMap().compute(expected.id(), (id, prior) -> {
            directory.attach(expected, loaded);
            return loaded;
        });
        return loaded;
    }

    public @Nullable IslandData active(UUID id) {
        var entry = directory.entry(id);
        return entry == null || entry.frozen() ? null : cached(entry);
    }

    public @Nullable IslandData cached(UUID id) {
        var entry = directory.entry(id);
        return entry == null ? null : cached(entry);
    }

    public @Nullable IslandData cached(IslandGridDirectory.Entry entry) {
        if (entry.hot() != null) return entry.hot();
        if (!entry.frozen()) loads.preload(entry.island(), () -> fetchActive(entry.island()), error -> logger.error("Cannot preload island {}", entry.id(), error));
        return null;
    }

    public <T> CompletableFuture<T> withPlayerLock(UUID player, Supplier<CompletableFuture<T>> task) {
        return players.run(player, task);
    }

    public <T> CompletableFuture<T> withIslandLock(UUID id, Supplier<CompletableFuture<T>> task) {
        return islands.run(id, task);
    }

    public CompletableFuture<IslandData> edit(UUID id, @Nullable UUID actor, Kind kind, Consumer<IslandData> action) {
        return withIslandLock(id, () -> load(id).thenCompose(data -> {
            var next = data.copy();
            action.accept(next);
            if (kind != Kind.TRANSFER) return save(data, next, actor, kind);
            var projected = directory.project(data, next);
            directory.setFrozen(id, true);
            return storage.run(data, com.aether.sky.api.IslandStorageParticipant.MutationKind.TRANSFER,
                    next.owner(), who -> !projected.visitor(who), staged -> {
                        var op = staged.meta().get(com.aether.sky.app.storage.StorageTransactions.MARKER);
                        if (op != null) next.meta().put(com.aether.sky.app.storage.StorageTransactions.MARKER, op);
                        return save(data, next, actor, kind);
                    }).whenComplete((result, error) -> directory.setFrozen(id, false));
        }));
    }

    public CompletableFuture<IslandData> save(IslandData old, IslandData next, @Nullable UUID actor, @Nullable Kind kind) {
        return save(old, next, actor, kind, session -> {}, () -> {});
    }

    public CompletableFuture<IslandData> save(IslandData old, IslandData next, @Nullable UUID actor, @Nullable Kind kind,
                                       SqlSession.SqlVoidWork onCommit, Runnable committedState) {
        return commit(old, next, actor, kind, onCommit).thenApply(committed -> {
            try {
                committedState.run();
                if (kind != null) listener.changed(old.view(), committed.view(), kind, actor);
            } catch (RuntimeException failure) {
                logger.error("Island {} committed at revision {} but publication failed",
                        committed.id(), committed.version(), failure);
            }
            return committed;
        });
    }

    /** Protect the preparation-to-publication interval from a concurrent policy swap. */
    private synchronized CompletableFuture<IslandData> commit(IslandData old, IslandData next, @Nullable UUID actor,
                                                               @Nullable Kind kind, SqlSession.SqlVoidWork changes) {
        if (installing != null) return installing.thenCompose(_ -> commit(old, next, actor, kind, changes));
        long start = System.nanoTime();
        writes++;
        try {
            return store.t.db.writeAsync(s -> {
                store.commit(s, old, next, actor, kind, changes);
                return directory.project(old, next);
            }).thenApply(access -> {
                publish(old, next, access);
                return next;
            }).whenComplete((_, error) -> {
                if (error != null) failures.increment();
                else {
                    commitNanos.add(System.nanoTime() - start);
                    commitsCompleted.increment();
                }
                finishWrite();
            });
        } catch (RuntimeException | Error failure) {
            failures.increment();
            writes--;
            throw failure;
        }
    }

    private synchronized void finishWrite() { writes--; }

    public void install(IslandPermissions.LiveState previous, IslandGridDirectory.Index index) {
        var done = new CompletableFuture<Void>();
        synchronized (this) {
            if (writes != 0 || installing != null) throw new SkyProblem("errors.stale");
            installing = done;
        }
        try {
            directory.install(previous, index, policy -> {
                if (policy.hasNewIds()) store.t.db.writeTransactionVoid(s -> FlagRegistry.persistIds(store.t, s, policy));
            });
        } finally {
            synchronized (this) { installing = null; }
            done.complete(null);
        }
    }

    private void publish(IslandData old, IslandData next, IslandAccessSnapshot access) {
        boolean active = next.status() == IslandStatus.ACTIVE;
        directory.update(next, old.members().keySet(), access);
        if (active) hot.put(next.id(), next);
        else hot.invalidate(next.id());
        if (old.status() != next.status() || !old.coops().equals(next.coops())) {
            old.coops().keySet().forEach(id -> {
                if (!next.coops().containsKey(id) || !active) expires.remove(next.id(), id);
            });
            if (active) {
                next.coops().forEach((player, grant) ->
                        expires.add(new CoopExpirations.Grant(next.id(), player, grant.expires(), grant.logout(), grant.grantedAt())));
            }
        }
    }
}

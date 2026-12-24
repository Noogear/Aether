package com.aether.sky.app;

import com.aether.sky.app.grid.IslandGridDirectory;
import com.aether.sky.api.SkyProblem;
import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.sky.api.SkyChangeEvent.Kind;
import com.aether.sky.domain.CoopExpirations;
import com.aether.sky.domain.IslandStatus;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class IslandRepository {
    final IslandStore store;
    final IslandGridDirectory directory;
    final KeyedCoalescer.SingleFlight<UUID> islands = new KeyedCoalescer.SingleFlight<>();
    final KeyedCoalescer.SingleFlight<UUID> players = new KeyedCoalescer.SingleFlight<>();
    final CoopExpirations expires = new CoopExpirations();
    final IslandPermissions flags;
    private final Cache<UUID, CompletableFuture<IslandData>> hot;
    private final SkyRuntime sky;

    IslandRepository(SkyRuntime sky, IslandStore store, boolean preload) {
        this.sky = sky;
        this.store = store;
        flags = sky.flags;
        directory = new IslandGridDirectory(store.grid);
        var builder = Caffeine.newBuilder();
        if (!preload) builder.maximumSize(4096).expireAfterAccess(Duration.ofMinutes(15));
        hot = builder.build();
    }

    void start(SqlSession s, boolean preload) {
        store.init(s);
        flags.persist(store.t, s);
        store.index(s, directory);
        directory.publish();
        s.forEachRow("SELECT island_id,player_uuid,expires_at,until_logout FROM " + store.t.coops, SqlSession.ParamBinder.NONE, r -> {
            expires.add(new CoopExpirations.Grant(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)), r.getLong(3), r.getInt(4) != 0));
        });
        if (preload) directory.all().forEach(view -> hot.put(view.id(), CompletableFuture.completedFuture(required(s, view.id()))));
    }

    IslandData required(SqlSession session, UUID id) {
        var data = store.load(session, id);
        if (data == null) throw new SkyProblem("errors.unknown");
        return data;
    }

    CompletableFuture<IslandData> load(UUID id) {
        if (directory.get(id) == null) return CompletableFuture.failedFuture(new SkyProblem("errors.unavailable"));
        CompletableFuture<IslandData> future = hot.get(id, key -> store.t.db.readAsync(s -> required(s, key)));
        if (!future.isDone() || future.isCompletedExceptionally()) {
            future.whenComplete((data, ex) -> {
                if (ex != null) hot.asMap().remove(id, future);
            });
        }
        return future.thenApply(d -> {
            if (d.status != IslandStatus.ACTIVE || directory.get(id) == null) throw new SkyProblem("errors.unavailable");
            return d;
        });
    }

    @Nullable IslandData cached(UUID id) {
        var future = hot.getIfPresent(id);
        if (future == null || future.isCompletedExceptionally()) {
            if (directory.get(id) != null) load(id);
            return null;
        }
        return future.getNow(null);
    }

    <T> CompletableFuture<T> locked(UUID id, Supplier<CompletableFuture<T>> task) {
        return islands.run(id, task);
    }

    CompletableFuture<IslandData> edit(UUID id, @Nullable UUID actor, Kind kind, Consumer<IslandData> action) {
        return locked(id, () -> load(id).thenCompose(data -> {
            var next = data.copy();
            action.accept(next);
            return save(data, next, actor, kind);
        }));
    }

    CompletableFuture<IslandData> save(IslandData old, IslandData next, @Nullable UUID actor, @Nullable Kind kind) {
        return save(old, next, actor, kind, session -> {});
    }

    CompletableFuture<IslandData> save(IslandData old, IslandData next, @Nullable UUID actor, @Nullable Kind kind,
                                       SqlSession.SqlVoidWork onCommit) {
        return save(old, next, actor, kind, onCommit, () -> {});
    }

    CompletableFuture<IslandData> save(IslandData old, IslandData next, @Nullable UUID actor, @Nullable Kind kind,
                                       SqlSession.SqlVoidWork onCommit, Runnable committedState) {
        return store.t.db.writeAsync(s -> {
            store.update(s, old, next);
            onCommit.execute(s);
            if (kind == null && actor != null && next.status == IslandStatus.ACTIVE) store.audit(s, next.id, actor, "GROWTH", next.name);
            if (kind != null) store.audit(s, next.id, actor, kind.name(), next.name);
            return next;
        }).thenApply(committed -> {
            committedState.run();
            publish(old, committed);
            if (kind != null) sky.changed(committed.view(), kind);
            return committed;
        });
    }

    void publish(IslandData old, IslandData next) {
        if (next.status == IslandStatus.ACTIVE) hot.put(next.id, CompletableFuture.completedFuture(next));
        else hot.invalidate(next.id);
        directory.update(next.view(), old.members.keySet(), next.members.keySet(), next.bans, next.status == IslandStatus.ACTIVE);
        old.coops.keySet().forEach(id -> {
            if (!next.coops.containsKey(id) || next.status != IslandStatus.ACTIVE) expires.remove(next.id, id);
        });
        if (next.status == IslandStatus.ACTIVE) {
            next.coops.forEach((player, grant) -> expires.add(new CoopExpirations.Grant(next.id, player, grant.expires(), grant.logout())));
        }
    }
}

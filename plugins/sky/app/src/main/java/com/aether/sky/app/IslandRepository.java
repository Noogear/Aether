package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor.IoDomain;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig;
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
    private final Cache<UUID, IslandData> hot;
    private final KeyedCoalescer.Loads<Island, IslandData> loads;
    private final SkyRuntime sky;
    private final SkyConfig.Storage storageCfg;

    IslandRepository(SkyRuntime sky, IslandStore store, SkyConfig.Storage storageCfg) {
        this.sky = sky;
        this.store = store;
        this.storageCfg = storageCfg;
        directory = new IslandGridDirectory(store.grid);
        loads = new KeyedCoalescer.Loads<>(sky.plugin.io(IoDomain.DATABASE));
        var builder = Caffeine.newBuilder().maximumSize(storageCfg.hotCacheSize());
        if (!storageCfg.preload()) builder.expireAfterAccess(Duration.ofMinutes(storageCfg.hotCacheMinutes()));
        hot = builder.evictionListener((UUID id, IslandData data, com.github.benmanes.caffeine.cache.RemovalCause cause) ->
                directory.evict(id, data)).build();
    }

    void start(SqlSession s, boolean preload) {
        store.init(s);
        sky.flags.persist(store.t, s);
        store.index(s, directory);
        directory.publish();
        s.forEachRow("SELECT c.island_id,c.player_uuid,c.expires_at,c.until_logout FROM " + store.t.coops
                + " c JOIN " + store.t.islands + " i ON i.id=c.island_id WHERE i.game_mode=? AND i.status='ACTIVE'",
                p -> p.setString(1, store.profile.id()), r -> expires.add(new CoopExpirations.Grant(
                        UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)), r.getLong(3), r.getInt(4) != 0)));
        if (preload) {
            store.loadAllActive(s, storageCfg.hotCacheSize()).forEach((id, data) -> {
                directory.attach(java.util.Objects.requireNonNull(directory.get(id)), data);
                hot.put(id, data);
            });
        }
    }

    IslandData required(SqlSession session, UUID id) {
        var data = store.load(session, id);
        if (data == null) throw new SkyProblem("errors.unknown");
        return data;
    }

    CompletableFuture<IslandData> load(UUID id) {
        var entry = directory.entry(id);
        if (entry == null || entry.phase == IslandGridDirectory.Phase.MUTATING) {
            return CompletableFuture.failedFuture(new SkyProblem("errors.unavailable"));
        }
        if (entry.hot != null && hot.getIfPresent(id) == entry.hot) {
            return CompletableFuture.completedFuture(entry.hot);
        }
        return loads.async(entry.island, () -> fetchActive(entry.island));
    }

    private IslandData fetchActive(Island expected) {
        var current = directory.entry(expected.id());
        if (current == null || current.island != expected) throw new SkyProblem("errors.stale");
        if (current.hot != null) return current.hot;
        IslandData loaded = store.t.db.readSnapshot(s -> required(s, expected.id()));
        if (loaded.status != IslandStatus.ACTIVE) throw new SkyProblem("errors.unavailable");
        hot.asMap().compute(expected.id(), (id, prior) -> {
            directory.attach(expected, loaded);
            return loaded;
        });
        return loaded;
    }

    @Nullable IslandData active(UUID id) {
        var entry = directory.entry(id);
        return entry == null || entry.frozen() ? null : cached(entry);
    }

    @Nullable IslandData cached(UUID id) {
        var entry = directory.entry(id);
        return entry == null ? null : cached(entry);
    }

    @Nullable IslandData cached(IslandGridDirectory.Entry entry) {
        if (entry.hot != null) return entry.hot;
        if (!entry.frozen()) loads.preload(entry.island, () -> fetchActive(entry.island), sky::log);
        return null;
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
        return store.commit(old, next, actor, kind, onCommit).thenApply(committed -> {
            publish(old, committed);
            try {
                committedState.run();
                if (kind != null) sky.changed(old.view(), committed.view(), kind, actor);
            } catch (RuntimeException failure) {
                sky.plugin.getSLF4JLogger().error("Island {} committed at revision {} but publication failed",
                        committed.id, committed.version, failure);
            }
            return committed;
        });
    }

    void publish(IslandData old, IslandData next) {
        boolean active = next.status == IslandStatus.ACTIVE;
        directory.update(next, old.members.keySet());
        if (active) hot.put(next.id, next);
        else hot.invalidate(next.id);
        if (old.status != next.status || !old.coops.equals(next.coops)) {
            old.coops.keySet().forEach(id -> {
                if (!next.coops.containsKey(id) || !active) expires.remove(next.id, id);
            });
            if (active) {
                next.coops.forEach((player, grant) ->
                        expires.add(new CoopExpirations.Grant(next.id, player, grant.expires(), grant.logout())));
            }
        }
    }
}

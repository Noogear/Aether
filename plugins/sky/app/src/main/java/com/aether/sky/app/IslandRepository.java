package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.grid.IslandGridDirectory;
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
    private final Cache<UUID, CompletableFuture<IslandData>> hot;
    private final SkyRuntime sky;
    private final SkyConfig.Storage storageCfg;

    IslandRepository(SkyRuntime sky, IslandStore store, SkyConfig.Storage storageCfg) {
        this.sky = sky;
        this.store = store;
        this.storageCfg = storageCfg;
        directory = new IslandGridDirectory(store.grid);
        var builder = Caffeine.newBuilder().maximumSize(storageCfg.hotCacheSize());
        if (!storageCfg.preload()) {
            builder.expireAfterAccess(Duration.ofMinutes(storageCfg.hotCacheMinutes()))
                    .removalListener((UUID k, CompletableFuture<IslandData> v, com.github.benmanes.caffeine.cache.RemovalCause c) -> {
                        if (c.wasEvicted()) {
                            IslandGridDirectory.Entry entry = directory.entry(k);
                            if (entry != null) entry.hot = null;
                        }
                    });
        }
        hot = builder.build();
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
                data.view();
                hot.put(id, CompletableFuture.completedFuture(data));
                IslandGridDirectory.Entry entry = directory.entry(id);
                if (entry != null) entry.hot = data;
            });
        }
    }

    IslandData required(SqlSession session, UUID id) {
        var data = store.load(session, id);
        if (data == null) throw new SkyProblem("errors.unknown");
        return data;
    }

    CompletableFuture<IslandData> load(UUID id) {
        IslandGridDirectory.Entry entry = directory.entry(id);
        if (entry == null) return CompletableFuture.failedFuture(new SkyProblem("errors.unavailable"));
        CompletableFuture<IslandData> cached = completedActive(id, entry);
        if (cached != null) return cached;
        return hot.get(id, this::fetchActive);
    }

    private @Nullable CompletableFuture<IslandData> completedActive(UUID id, IslandGridDirectory.Entry entry) {
        CompletableFuture<IslandData> existing = hot.getIfPresent(id);
        if (existing == null) return null;
        if (existing.isCompletedExceptionally()) {
            hot.asMap().remove(id, existing);
            return null;
        }
        if (!existing.isDone()) return null;
        IslandData d = existing.getNow(null);
        if (d == null || d.status != IslandStatus.ACTIVE) return null;
        entry.hot = d;
        return existing;
    }

    private CompletableFuture<IslandData> fetchActive(UUID key) {
        CompletableFuture<IslandData> fetch = store.t.db.readAsync(s -> {
            IslandData d = required(s, key);
            if (d.status != IslandStatus.ACTIVE || directory.entry(key) == null) {
                throw new SkyProblem("errors.unavailable");
            }
            d.view();
            return d;
        });
        fetch.whenComplete((data, ex) -> {
            IslandGridDirectory.Entry cur = directory.entry(key);
            boolean valid = ex == null && data != null && data.status == IslandStatus.ACTIVE && cur != null;
            if (!valid) {
                hot.asMap().remove(key, fetch);
                if (cur != null && ex != null) cur.hot = null;
            } else {
                cur.hot = data;
            }
        });
        return fetch;
    }

    @Nullable IslandData cached(UUID id) {
        IslandGridDirectory.Entry entry = directory.entry(id);
        if (entry == null) return null;
        if (entry.hot instanceof IslandData fast && fast.status == IslandStatus.ACTIVE) return fast;
        var future = hot.getIfPresent(id);
        if (future == null || future.isCompletedExceptionally()) {
            if (future != null) hot.asMap().remove(id, future);
            load(id);
            return null;
        }
        IslandData data = future.getNow(null);
        if (data != null && data.status == IslandStatus.ACTIVE) {
            entry.hot = data;
            return data;
        }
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
        Island view = next.view();
        boolean active = next.status == IslandStatus.ACTIVE;
        IslandGridDirectory.Presence presence = active ? IslandGridDirectory.Presence.ACTIVE
                : next.status == IslandStatus.MUTATING ? IslandGridDirectory.Presence.FROZEN
                : IslandGridDirectory.Presence.REMOVED;
        if (active) hot.put(next.id, CompletableFuture.completedFuture(next));
        else hot.invalidate(next.id);
        directory.update(view, old.members.keySet(), next.members.keySet(), next.bans, next.worldLocks(), presence);
        if (active) {
            IslandGridDirectory.Entry entry = directory.entry(next.id);
            if (entry != null) entry.hot = next;
        }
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

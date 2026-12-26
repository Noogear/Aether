package com.aether.sky.addon.skyblock;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Orders reads, increments and clears by account, including work accepted while offline. */
final class ResetStats implements SessionListener {
    private static final int UNLOADED = -1, LOADING = -2;
    private static final String STAT = "skyblock_resets";
    private final SessionRegistry sessions;
    private final SkyService sky;
    private final SessionKey<AtomicInteger> key;
    private final KeyedCoalescer.Ordered<UUID> updates = new KeyedCoalescer.Ordered<>();

    ResetStats(SessionRegistry sessions, SkyService sky, ResourceScope scope) {
        this.sessions = sessions;
        this.sky = sky;
        key = sessions.keys().register("aethersky_skyblock:resets", ignored -> new AtomicInteger(UNLOADED), null, false, scope);
        sessions.addListener(this, scope);
        scope.own(sky.onReady(() -> {
            for (var session : sessions.onlineSnapshot()) {
                if (session.bukkitPlayer() != null) load(session);
            }
        }));
    }

    @Override public void onJoin(AetherSession session, Player player) {
        if (sky.ready()) load(session);
    }

    private void load(AetherSession session) {
        UUID id = session.playerId();
        if (sessions.find(id) != session) return;
        var cached = session.getOrCreate(key);
        if (!cached.compareAndSet(UNLOADED, LOADING)) return;
        read(id).whenComplete((count, error) -> {
            if (error == null) return;
            cached.compareAndSet(LOADING, UNLOADED);
            LoggerFactory.getLogger(ResetStats.class).warn("Failed to load resets for {}", id, error);
        });
    }

    int cached(UUID id) {
        var session = sessions.find(id);
        var count = session == null ? null : session.get(key);
        return count == null ? 0 : Math.max(0, count.get());
    }

    CompletableFuture<Integer> read(UUID id) {
        return update(id, () -> sky.playerStat(id, STAT));
    }

    CompletableFuture<Integer> increment(UUID id) {
        return update(id, () -> sky.incrementPlayerStat(id, STAT, 1));
    }

    CompletableFuture<Integer> clear(UUID id) {
        return update(id, () -> sky.clearPlayerStat(id, STAT).thenApply(v -> 0));
    }

    private CompletableFuture<Integer> update(UUID id, Supplier<CompletableFuture<Integer>> operation) {
        var session = sessions.find(id);
        var count = session == null ? null : session.getOrCreate(key);
        return updates.submit(id, () -> operation.get().thenApply(value -> {
            if (count != null && sessions.find(id) == session) count.set(value);
            return value;
        }));
    }
}

package com.aether.engine.ui.hud;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.engine.internal.HudOutput;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One serial owner from first publication through the final packet or session detach. */
final class HudPlayerState implements Runnable {
    private static final int HEARTBEAT_TICKS = 10;
    static final long NEVER = Long.MAX_VALUE;

    static boolean due(long at, long now) { return at != NEVER && now - at >= 0; }
    static long earlier(long a, long b) {
        return b == NEVER || a != NEVER && a - b <= 0 ? a : b;
    }
    static long expiration(long now, long ttlMillis) {
        return ttlMillis <= 0 ? NEVER : now + TimeUnit.MILLISECONDS.toNanos(ttlMillis);
    }

    final ActionBarLayers actions = new ActionBarLayers();
    private final AetherSession session;
    private final SessionKey<HudPlayerState> key;
    private final ShardedEventLoop loop;
    private final LongSupplier clock;
    private final HudOutput output;
    private @Nullable BossBarLayers bosses;
    private @Nullable Registration heartbeat;
    private long next = NEVER;

    HudPlayerState(AetherSession session, SessionKey<HudPlayerState> key, ShardedEventLoop loop,
                   LongSupplier clock, HudOutput output) {
        this.session = session;
        this.key = key;
        this.loop = loop;
        this.clock = clock;
        this.output = output;
    }

    void setBoss(Key source, HudArbitrator.BossBarSpec spec, long expires, long now, int limit) {
        if (bosses == null) bosses = new BossBarLayers(limit, output);
        bosses.set(source, spec, expires, now);
    }

    void removeBoss(Key source, long now) {
        if (bosses != null) bosses.remove(source, now);
    }

    void apply(HudArbitrator.Mutation mutation) {
        try {
            commit(mutation.apply(this, clock.getAsLong()));
        } catch (RuntimeException | Error failure) {
            retire(failure);
            throw failure;
        }
    }

    /** ShardTicker spreads these subscriptions across ten phases of the shared shard clock. */
    @Override public void run() {
        long now = clock.getAsLong();
        if (!due(next, now) || session.get(key) != this) return;
        try {
            if (bosses != null) bosses.tick(now);
            commit(actions.tick(now));
        } catch (RuntimeException | Error failure) {
            retire(failure);
            throw failure;
        }
    }

    private void commit(@Nullable Component action) {
        if (bosses != null && bosses.empty()) bosses = null;
        next = bosses == null ? actions.next() : earlier(actions.next(), bosses.next());
        if (next == NEVER) {
            unsubscribe();
            if (bosses == null && actions.empty()) session.remove(key, this);
        } else if (heartbeat == null && loop.isRunning()) {
            heartbeat = loop.registerTick(HEARTBEAT_TICKS, this);
        }
        if (action != null) output.actionBar(action);
    }

    private void unsubscribe() {
        if (heartbeat == null) return;
        heartbeat.close();
        heartbeat = null;
    }

    private void retire(Throwable failure) {
        if (!session.remove(key, this)) return;
        unsubscribe();
        // Persistent bars have no client timeout. Release their IDs before the next publication.
        if (bosses != null) {
            try {
                bosses.clear();
            } catch (RuntimeException cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
        }
    }

    /** Key removal can originate on Netty. Dispose also handles host teardown after the last frame. */
    void detach() {
        loop.dispose(() -> {
            unsubscribe();
            if (!session.matches(null, null)) return;
            if (bosses != null) bosses.clear();
            if (!actions.empty()) output.actionBar(Component.empty());
        });
    }
}

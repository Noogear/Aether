package com.aether.engine.ui.hud;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.HudOutput;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Routes immutable publications to their original session's serial shard. All commands, including
 * submissions from the owner itself, enter the same FIFO. Durations start at publication.
 * A boolean result signals shard admission. Output failures are reported by the shard.
 */
@ThreadSafe
public final class HudArbitrator implements AutoCloseable {

    public static final int DEFAULT_MAX_VISIBLE_BOSSBARS = 3;

    /** Immutable specification for one keyed ActionBar layer inside a batched publication. */
    public record ActionBarSpec(Key sourceKey, int priority, Component message, long ttlMillis) {
        public ActionBarSpec {
            Objects.requireNonNull(sourceKey, "sourceKey");
            Objects.requireNonNull(message, "message");
        }
    }

    /** Immutable specification for a keyed BossBar slot ({@code ttlMillis <= 0} means persistent). */
    public record BossBarSpec(
            int priority,
            Component title,
            float progress,
            BossBar.Color color,
            BossBar.Overlay overlay,
            long ttlMillis
    ) {
        public BossBarSpec {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(color, "color");
            Objects.requireNonNull(overlay, "overlay");
            if (!Float.isFinite(progress) || progress < 0.0F || progress > 1.0F) {
                throw new IllegalArgumentException("BossBar progress must be in [0.0, 1.0]: " + progress);
            }
        }
    }

    private final SessionRegistry sessions;
    private final ShardedEventLoopGroup loops;
    private final HudOutput.Factory outputs;
    private final int maxVisibleBossBars;
    private final LongSupplier clock;
    final SessionKey<HudPlayerState> hudKey;
    private volatile boolean closed;

    public HudArbitrator(SessionRegistry sessions, ShardedEventLoopGroup loops) {
        this(sessions, loops, DEFAULT_MAX_VISIBLE_BOSSBARS, System::nanoTime);
    }

    HudArbitrator(SessionRegistry sessions, ShardedEventLoopGroup loops, int limit, LongSupplier clock) {
        if (limit < 1) throw new IllegalArgumentException("maxVisibleBossBars must be positive");
        this.sessions = sessions;
        this.loops = loops;
        this.outputs = sessions.requireCapability(HudOutput.Factory.class);
        this.maxVisibleBossBars = limit;
        this.clock = clock;
        hudKey = sessions.keys().register("aether:hud_state", null, HudPlayerState::detach, false);
    }

    /** A player reference may outlive its login. Only the original joined player can publish. */
    public boolean setActionBar(Player viewer, Key sourceKey, int priority, Component message, long ttlMillis) {
        var session = sessions.findOnline(viewer);
        return session != null && setActionBar(session, sourceKey, priority, message, ttlMillis);
    }

    public boolean setActionBar(AetherSession session, Key sourceKey, int priority, Component message, long ttlMillis) {
        var layer = message(sourceKey, priority, message, ttlMillis);
        return publish(session, (state, now) -> state.actions.set(layer, now));
    }

    /** Atomically publishes multiple ActionBar layers on the viewer's shard in a single dispatch. */
    public boolean setActionBars(Player viewer, List<ActionBarSpec> specs) {
        var session = sessions.findOnline(viewer);
        return session != null && setActionBars(session, specs);
    }

    public boolean setActionBars(AetherSession session, List<ActionBarSpec> specs) {
        Objects.requireNonNull(specs, "specs");
        if (specs.isEmpty()) return true;
        if (specs.size() == 1) {
            var s = specs.getFirst();
            return setActionBar(session, s.sourceKey(), s.priority(), s.message(), s.ttlMillis());
        }
        long now = clock.getAsLong();
        List<ActionBarLayers.Layer> layers = new ArrayList<>(specs.size());
        for (int i = 0, n = specs.size(); i < n; i++) {
            var s = specs.get(i);
            layers.add(new ActionBarLayers.Layer(
                    s.sourceKey(), s.priority(), s.message(), null, HudPlayerState.expiration(now, s.ttlMillis())
            ));
        }
        return publish(session, (state, tickNow) -> state.actions.setAll(layers, tickNow));
    }

    private ActionBarLayers.Layer message(Key key, int priority, Component text, long ttlMillis) {
        return new ActionBarLayers.Layer(Objects.requireNonNull(key), priority, Objects.requireNonNull(text),
                null, HudPlayerState.expiration(clock.getAsLong(), ttlMillis));
    }

    /** Owns a sequence of updates for one operation, including its final conditional clear. */
    public final class ActionBar implements Registration {
        private final @Nullable AetherSession session;
        private final Key key;
        private final int priority;
        // The owner shard alone observes the current publication and terminal state.
        private ActionBarLayers.@Nullable Layer latest;
        private boolean finished;

        private ActionBar(@Nullable AetherSession session, Key key, int priority) {
            this.session = session;
            this.key = Objects.requireNonNull(key);
            this.priority = priority;
        }

        public boolean show(Component text, long ttlMillis) {
            return publish(message(key, priority, text, ttlMillis));
        }

        /** Frames for 1, 2, ... seconds left. Close only removes this operation's latest layer. */
        public boolean countdown(List<? extends Component> frames, long deadlineNanos) {
            List<Component> seconds = List.copyOf(frames);
            if (seconds.isEmpty()) throw new IllegalArgumentException("Countdown needs at least one frame");
            return publish(new ActionBarLayers.Layer(key, priority, seconds.getLast(), seconds, deadlineNanos));
        }

        private boolean publish(ActionBarLayers.Layer layer) {
            return session != null && !closed && loops.shardFor(session.playerId()).tryExecute(() -> {
                if (finished) return;
                latest = layer;
                apply(session, true, (state, now) -> state.actions.set(layer, now));
            });
        }

        @Override public void close() {
            if (session == null || closed) return;
            loops.shardFor(session.playerId()).dispose(() -> {
                finished = true;
                var layer = latest;
                latest = null;
                if (layer != null) apply(session, false, (state, now) -> state.actions.remove(layer, now));
            });
        }
    }

    /** An offline operation has no audience, even if the player joins later. */
    public ActionBar openActionBar(@Nullable AetherSession session, Key key, int priority) {
        return new ActionBar(session, key, priority);
    }

    public void clearActionBar(AetherSession session, Key sourceKey) {
        Objects.requireNonNull(sourceKey, "sourceKey");
        clear(session, (state, now) -> state.actions.remove(sourceKey, now));
    }

    public boolean setBossBar(AetherSession session, Key barKey, BossBarSpec spec) {
        Objects.requireNonNull(barKey, "barKey");
        long expires = HudPlayerState.expiration(clock.getAsLong(), spec.ttlMillis());
        return publish(session, (state, now) -> {
            state.setBoss(barKey, spec, expires, now, maxVisibleBossBars);
            return null;
        });
    }

    public void clearBossBar(AetherSession session, Key barKey) {
        Objects.requireNonNull(barKey, "barKey");
        clear(session, (state, now) -> {
            state.removeBoss(barKey, now);
            return null;
        });
    }

    @Override public void close() {
        closed = true;
        sessions.keys().unregister(hudKey);
    }

    @FunctionalInterface
    interface Mutation {
        @Nullable Component apply(HudPlayerState state, long now);
    }

    private boolean publish(AetherSession session, Mutation mutation) {
        return !closed && loops.shardFor(session.playerId()).tryExecute(() -> apply(session, true, mutation));
    }

    private void clear(AetherSession session, Mutation mutation) {
        if (!closed) loops.shardFor(session.playerId()).dispose(() -> apply(session, false, mutation));
    }

    private void apply(AetherSession session, boolean create, Mutation mutation) {
        if (closed) return;
        var state = session.get(hudKey);
        if (state == null && create) state = attach(session);
        if (state != null) state.apply(mutation);
    }

    private @Nullable HudPlayerState attach(AetherSession session) {
        // The sealed session implementation owns both the public slots and its private PLAY binding.
        var output = outputs.bind((SessionInternalAccess.PlaySession) session);
        if (output == null) return null;
        var state = new HudPlayerState(session, hudKey, Objects.requireNonNull(loops.currentShard()), clock, output);
        session.getAndSet(hudKey, state);
        if (closed) {
            session.remove(hudKey, state);
            return null;
        }
        return session.get(hudKey);
    }
}

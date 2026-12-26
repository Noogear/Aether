package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import net.kyori.adventure.key.Key;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Event-driven, topic-keyed {@link MenuSession} refresh bus.
 * Coalesces bursts of domain topic updates into a single entity-thread refresh per open menu
 * session and automatically prunes closed sessions.
 */
@ThreadSafe
public final class MenuRefreshBus implements AutoCloseable {

    private static final class Subscription {
        final Set<Key> keys;
        final MenuSession session;
        final Runnable callback;
        final BiConsumer<Runnable, Runnable> dispatch;
        final Refresh refresh = new Refresh();
        volatile boolean cancelled;

        Subscription(Set<Key> keys, MenuSession session, Runnable callback, BiConsumer<Runnable, Runnable> dispatch) {
            this.keys = Set.copyOf(keys);
            this.session = session;
            this.callback = callback;
            this.dispatch = dispatch;
        }
    }

    private final ConcurrentHashMap<Key, Set<Subscription>> topics = new ConcurrentHashMap<>();

    /** Subscribes an open {@link MenuSession} to all supplied topics, deferring coalesced refreshes onto its entity thread. */
    public Registration subscribe(MenuSession session, Set<Key> keys, Runnable onRefresh, AetherScheduler scheduler) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(onRefresh, "onRefresh");
        Objects.requireNonNull(scheduler, "scheduler");
        return subscribeWithDispatch(session, keys, onRefresh,
                (task, retired) -> scheduler.deferOnEntity(session.viewer(), task, retired));
    }

    Registration subscribeWithDispatch(MenuSession session, Set<Key> keys, Runnable onRefresh, BiConsumer<Runnable, Runnable> dispatch) {
        Subscription sub = new Subscription(keys, session, onRefresh, dispatch);
        for (Key topic : sub.keys) {
            topics.compute(topic, (key, existing) -> {
                Set<Subscription> subscribers = existing == null ? ConcurrentHashMap.newKeySet() : existing;
                subscribers.add(sub);
                return subscribers;
            });
        }
        return () -> removeSubscription(sub);
    }

    /**
     * Publishes an update notification on {@code topic}, scheduling at most one pending refresh per
     * subscribed open session (burst-coalesced) and pruning closed sessions lazily.
     */
    public int publish(Key topic) {
        Set<Subscription> subs = topics.get(Objects.requireNonNull(topic, "topic"));
        if (subs == null || subs.isEmpty()) return 0;
        int notified = 0;
        for (Subscription sub : subs) {
            if (sub.cancelled || sub.session.isClosed()) {
                removeSubscription(sub);
                continue;
            }
            if (sub.refresh.submit(sub.dispatch, () -> {
                if (sub.cancelled || sub.session.isClosed()) removeSubscription(sub);
                else sub.callback.run();
            })) notified++;
        }
        return notified;
    }

    public int subscriberCount(Key topic) {
        Set<Subscription> subs = topics.get(Objects.requireNonNull(topic, "topic"));
        return subs == null ? 0 : subs.size();
    }

    @Override
    public void close() {
        for (Set<Subscription> subs : topics.values()) {
            for (Subscription sub : subs) sub.cancelled = true;
            subs.clear();
        }
        topics.clear();
    }

    private void removeSubscription(Subscription sub) {
        sub.cancelled = true;
        for (Key topic : sub.keys) {
            topics.computeIfPresent(topic, (key, subs) -> {
                subs.remove(sub);
                return subs.isEmpty() ? null : subs;
            });
        }
    }
}

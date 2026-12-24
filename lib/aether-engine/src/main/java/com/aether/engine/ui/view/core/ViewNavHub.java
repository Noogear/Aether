package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Managed per-player cross-plugin and cross-view navigation stack storing view-agnostic
 * {@link NavFrame} entries with command-transition guards, bounded depth ({@value #MAX_DEPTH}),
 * monotonic epochs, and automatic disconnect cleanup.
 */
@ThreadSafe
public final class ViewNavHub implements AutoCloseable {

    public static final int MAX_DEPTH = 16;

    /** View-agnostic navigation frame compatible with both container menus, Paper Dialogs, and extensible view types. */
    public record NavFrame(PrevSnapshot snapshot, Runnable reopen) {
        public NavFrame {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(reopen, "reopen");
        }
    }

    private static final long ASYNC_TRANSITION_TTL_NANOS = 5_000_000_000L;

    private static final class PlayerNav {
        final Deque<NavFrame> stack = new ArrayDeque<>();
        int transitionDepth;
        int asyncTransitionDepth;
        long asyncTransitionExpiresNanos;
        long epoch;
        volatile int cachedDepth;
        volatile long cachedEpoch;
    }

    private final ConcurrentHashMap<UUID, PlayerNav> byPlayer = new ConcurrentHashMap<>();
    private final LifecycleListener lifecycleListener = new LifecycleListener();

    /** Pushes {@code frame} onto {@code playerId}'s stack (trimming oldest root beyond {@value #MAX_DEPTH}). */
    public int push(UUID playerId, NavFrame frame) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(frame, "frame");
        PlayerNav nav = byPlayer.computeIfAbsent(playerId, ignored -> new PlayerNav());
        synchronized (nav) {
            nav.cachedEpoch = ++nav.epoch;
            while (nav.stack.size() >= MAX_DEPTH) nav.stack.removeLast();
            nav.stack.push(frame);
            int size = nav.stack.size();
            nav.cachedDepth = size;
            return size;
        }
    }

    /** Updates the active view without letting a background refresh replace an overlaid dialog. */
    public void updateTop(UUID playerId, NavFrame frame) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(frame, "frame");
        PlayerNav nav = byPlayer.get(playerId);
        if (nav == null) return;
        synchronized (nav) {
            NavFrame active = nav.stack.peek();
            if (active == null || !active.snapshot().menuId().equals(frame.snapshot().menuId())) return;
            nav.stack.pop();
            nav.stack.push(frame);
        }
    }

    /** Returns the snapshot directly beneath the active top frame, or {@link PrevSnapshot#EMPTY}. */
    public PrevSnapshot previousSnapshot(UUID playerId) {
        PlayerNav nav = byPlayer.get(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return PrevSnapshot.EMPTY;
        synchronized (nav) {
            if (nav.stack.size() <= 1) return PrevSnapshot.EMPTY;
            var it = nav.stack.iterator();
            it.next();
            return it.next().snapshot();
        }
    }

    /** Returns the snapshot of the current top frame (used before pushing a child view). */
    public PrevSnapshot topSnapshot(UUID playerId) {
        PlayerNav nav = byPlayer.get(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return PrevSnapshot.EMPTY;
        synchronized (nav) {
            NavFrame top = nav.stack.peek();
            return top != null ? top.snapshot() : PrevSnapshot.EMPTY;
        }
    }

    public int depth(UUID playerId) {
        PlayerNav nav = byPlayer.get(Objects.requireNonNull(playerId, "playerId"));
        return nav == null ? 0 : nav.cachedDepth;
    }

    public boolean canGoBack(UUID playerId) { return depth(playerId) > 1; }

    public long epoch(UUID playerId) {
        PlayerNav nav = byPlayer.get(Objects.requireNonNull(playerId, "playerId"));
        return nav == null ? 0L : nav.cachedEpoch;
    }

    public long bumpEpoch(UUID playerId) {
        PlayerNav nav = byPlayer.computeIfAbsent(Objects.requireNonNull(playerId, "playerId"), ignored -> new PlayerNav());
        synchronized (nav) {
            long next = ++nav.epoch;
            nav.cachedEpoch = next;
            return next;
        }
    }

    /** Removes the top frame only when it matches {@code expected}, preserving parent frames. */
    public boolean popTop(UUID playerId, NavFrame expected) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(expected, "expected");
        PlayerNav nav = byPlayer.get(playerId);
        if (nav == null) return false;
        synchronized (nav) {
            if (nav.stack.peek() != expected) return false;
            nav.stack.pop();
            nav.cachedEpoch = ++nav.epoch;
            int size = nav.stack.size();
            nav.cachedDepth = size;
            if (size == 0) byPlayer.remove(playerId, nav);
            return true;
        }
    }

    /** Pops the active frame and reopens the parent frame inside a transition guard. */
    public boolean back(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        PlayerNav nav = byPlayer.get(playerId);
        if (nav == null) return false;
        NavFrame parent;
        synchronized (nav) {
            if (nav.stack.size() <= 1) {
                nav.stack.clear();
                nav.cachedDepth = 0;
                nav.cachedEpoch = ++nav.epoch;
                return false;
            }
            nav.stack.pop();
            parent = nav.stack.peek();
            nav.cachedDepth = nav.stack.size();
            nav.cachedEpoch = ++nav.epoch;
        }
        if (parent == null) return false;
        runInTransition(playerId, parent.reopen());
        return true;
    }

    /** Executes {@code action} with the command/view transition guard active for {@code playerId}. */
    public void runInTransition(UUID playerId, Runnable action) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(action, "action");
        PlayerNav nav = byPlayer.computeIfAbsent(playerId, ignored -> new PlayerNav());
        synchronized (nav) { nav.transitionDepth++; }
        try {
            action.run();
        } finally {
            synchronized (nav) { nav.transitionDepth = Math.max(0, nav.transitionDepth - 1); }
        }
    }

    /** Begins a bounded async view transition guard (auto-expiring after 5s if leaked). */
    public Registration beginAsyncTransition(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        PlayerNav nav = byPlayer.computeIfAbsent(playerId, ignored -> new PlayerNav());
        synchronized (nav) {
            nav.asyncTransitionDepth++;
            nav.asyncTransitionExpiresNanos = System.nanoTime() + ASYNC_TRANSITION_TTL_NANOS;
        }
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (!closed.compareAndSet(false, true)) return;
            byPlayer.computeIfPresent(playerId, (k, existing) -> {
                if (existing != nav) return existing;
                synchronized (nav) {
                    nav.asyncTransitionDepth = Math.max(0, nav.asyncTransitionDepth - 1);
                    if (nav.asyncTransitionDepth == 0) nav.asyncTransitionExpiresNanos = 0L;
                    return nav.stack.isEmpty() && nav.transitionDepth == 0 && nav.asyncTransitionDepth == 0 ? null : nav;
                }
            });
        };
    }

    public boolean isInTransition(UUID playerId) {
        PlayerNav nav = byPlayer.get(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return false;
        synchronized (nav) {
            if (nav.transitionDepth > 0) return true;
            if (nav.asyncTransitionDepth > 0) {
                if ((nav.asyncTransitionExpiresNanos - System.nanoTime()) > 0L) return true;
                nav.asyncTransitionDepth = 0;
                nav.asyncTransitionExpiresNanos = 0L;
            }
            return false;
        }
    }

    /** Clears all navigation frames for {@code playerId}. */
    public void clear(UUID playerId) {
        PlayerNav nav = byPlayer.remove(Objects.requireNonNull(playerId, "playerId"));
        if (nav != null) {
            synchronized (nav) {
                nav.stack.clear();
                nav.cachedDepth = 0;
                nav.cachedEpoch = ++nav.epoch;
            }
        }
    }

    /** Registers Bukkit quit cleanup hooks for navigation stacks; close handle to unregister. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(lifecycleListener, owner);
        return () -> HandlerList.unregisterAll(lifecycleListener);
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(lifecycleListener);
        byPlayer.clear();
    }

    private final class LifecycleListener implements Listener {
        @EventHandler
        public void onPlayerQuit(PlayerQuitEvent event) { clear(event.getPlayer().getUniqueId()); }
    }
}

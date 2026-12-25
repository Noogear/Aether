package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Managed per-player cross-plugin and cross-view navigation stack stored inside
 * {@link SessionRegistry}, with bounded depth ({@value #MAX_DEPTH}) and automatic disconnect cleanup.
 */
@ThreadSafe
public final class ViewNavHub implements AutoCloseable {

    public static final int MAX_DEPTH = 16;

    /** View-agnostic navigation frame compatible with container menus, Paper Dialogs, and custom views. */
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

    private final SessionRegistry sessions;
    private final SessionKey<PlayerNav> navKey;

    public ViewNavHub() {
        this(SessionRegistry.forStandalone());
    }

    public ViewNavHub(SessionRegistry sessions) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.navKey = sessions.keys().register("aether:view_nav_stack", _ -> new PlayerNav(), ViewNavHub::clearNav, false);
    }

    public int push(UUID playerId, NavFrame frame) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(frame, "frame");
        PlayerNav nav = getOrCreateNav(playerId);
        if (nav == null) return 0;
        synchronized (nav) {
            nav.cachedEpoch = ++nav.epoch;
            while (nav.stack.size() >= MAX_DEPTH) nav.stack.removeLast();
            nav.stack.push(frame);
            int size = nav.stack.size();
            nav.cachedDepth = size;
            return size;
        }
    }

    public void updateTop(UUID playerId, NavFrame frame) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(frame, "frame");
        PlayerNav nav = findNav(playerId);
        if (nav == null) return;
        synchronized (nav) {
            NavFrame active = nav.stack.peek();
            if (active == null || !active.snapshot().menuId().equals(frame.snapshot().menuId())) return;
            nav.stack.pop();
            nav.stack.push(frame);
        }
    }

    public PrevSnapshot previousSnapshot(UUID playerId) {
        PlayerNav nav = findNav(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return PrevSnapshot.EMPTY;
        synchronized (nav) {
            if (nav.stack.size() <= 1) return PrevSnapshot.EMPTY;
            var it = nav.stack.iterator();
            it.next();
            return it.next().snapshot();
        }
    }

    public PrevSnapshot topSnapshot(UUID playerId) {
        PlayerNav nav = findNav(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return PrevSnapshot.EMPTY;
        synchronized (nav) {
            NavFrame top = nav.stack.peek();
            return top != null ? top.snapshot() : PrevSnapshot.EMPTY;
        }
    }

    public int depth(UUID playerId) {
        PlayerNav nav = findNav(Objects.requireNonNull(playerId, "playerId"));
        return nav == null ? 0 : nav.cachedDepth;
    }

    public boolean canGoBack(UUID playerId) { return depth(playerId) > 1; }

    public long epoch(UUID playerId) {
        PlayerNav nav = findNav(Objects.requireNonNull(playerId, "playerId"));
        return nav == null ? 0L : nav.cachedEpoch;
    }

    public long bumpEpoch(UUID playerId) {
        PlayerNav nav = getOrCreateNav(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return 0L;
        synchronized (nav) {
            long next = ++nav.epoch;
            nav.cachedEpoch = next;
            return next;
        }
    }

    public boolean popTop(UUID playerId, NavFrame expected) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(expected, "expected");
        AetherSession session = sessions.find(playerId);
        PlayerNav nav = session != null ? session.get(navKey) : null;
        if (nav == null) return false;
        synchronized (nav) {
            if (nav.stack.peek() != expected) return false;
            nav.stack.pop();
            nav.cachedEpoch = ++nav.epoch;
            int size = nav.stack.size();
            nav.cachedDepth = size;
            if (size == 0 && nav.transitionDepth == 0 && nav.asyncTransitionDepth == 0) {
                session.update(navKey, cur -> cur == nav ? null : cur);
            }
            return true;
        }
    }

    public boolean back(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        PlayerNav nav = findNav(playerId);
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

    public void runInTransition(UUID playerId, Runnable action) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(action, "action");
        PlayerNav nav = getOrCreateNav(playerId);
        if (nav == null) {
            action.run();
            return;
        }
        synchronized (nav) { nav.transitionDepth++; }
        try {
            action.run();
        } finally {
            synchronized (nav) { nav.transitionDepth = Math.max(0, nav.transitionDepth - 1); }
        }
    }

    public Registration beginAsyncTransition(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return () -> {};
        PlayerNav nav = session.getOrCreate(navKey);
        synchronized (nav) {
            nav.asyncTransitionDepth++;
            nav.asyncTransitionExpiresNanos = System.nanoTime() + ASYNC_TRANSITION_TTL_NANOS;
        }
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (!closed.compareAndSet(false, true)) return;
            synchronized (nav) {
                nav.asyncTransitionDepth = Math.max(0, nav.asyncTransitionDepth - 1);
                if (nav.asyncTransitionDepth == 0) nav.asyncTransitionExpiresNanos = 0L;
                if (nav.stack.isEmpty() && nav.transitionDepth == 0 && nav.asyncTransitionDepth == 0) {
                    session.update(navKey, cur -> cur == nav ? null : cur);
                }
            }
        };
    }

    public boolean isInTransition(UUID playerId) {
        PlayerNav nav = findNav(Objects.requireNonNull(playerId, "playerId"));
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

    public void clear(UUID playerId) {
        AetherSession session = sessions.find(Objects.requireNonNull(playerId, "playerId"));
        PlayerNav nav = session != null ? session.remove(navKey) : null;
        if (nav != null) clearNav(nav);
    }

    @Override
    public void close() {
        for (AetherSession session : sessions.onlineSnapshot()) {
            PlayerNav nav = session.remove(navKey);
            if (nav != null) clearNav(nav);
        }
        sessions.keys().unregister(navKey);
    }

    private @Nullable PlayerNav findNav(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(navKey) : null;
    }

    private @Nullable PlayerNav getOrCreateNav(UUID playerId) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        return session != null ? session.getOrCreate(navKey) : null;
    }

    private static void clearNav(PlayerNav nav) {
        synchronized (nav) {
            nav.stack.clear();
            nav.cachedDepth = 0;
            nav.cachedEpoch = ++nav.epoch;
        }
    }
}

package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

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

    private static final class PlayerNav {
        final Deque<NavFrame> stack = new ArrayDeque<>();
        int transitionDepth;
        volatile int cachedDepth;
        volatile long epoch;
    }

    private final SessionRegistry sessions;
    private final SessionKey<PlayerNav> navKey;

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
            ++nav.epoch;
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
        return nav == null ? 0L : nav.epoch;
    }

    public long bumpEpoch(UUID playerId) {
        PlayerNav nav = getOrCreateNav(Objects.requireNonNull(playerId, "playerId"));
        if (nav == null) return 0L;
        synchronized (nav) {
            return ++nav.epoch;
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
            ++nav.epoch;
            int size = nav.stack.size();
            nav.cachedDepth = size;
            if (size == 0 && nav.transitionDepth == 0) {
                session.update(navKey, cur -> cur == nav ? null : cur);
            }
            return true;
        }
    }

    /** Drop a consumed step without reopening its parent or affecting an unrelated view. */
    public boolean discardTop(UUID playerId, String expectedMenu) {
        PlayerNav nav = findNav(playerId);
        if (nav == null) return false;
        NavFrame top;
        synchronized (nav) {
            top = nav.stack.peek();
        }
        return top != null && top.snapshot().menuId().equals(expectedMenu) && popTop(playerId, top);
    }

    /** Resume the current frame with its draft and page intact. Call on the viewer's entity thread. */
    public boolean reopenTop(UUID playerId) {
        PlayerNav nav = findNav(playerId);
        if (nav == null) return false;
        NavFrame frame;
        synchronized (nav) {
            frame = nav.stack.peek();
            if (frame == null) return false;
            ++nav.epoch;
        }
        runInTransition(playerId, frame.reopen());
        return true;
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
                ++nav.epoch;
                return false;
            }
            nav.stack.pop();
            parent = Objects.requireNonNull(nav.stack.peek());
            nav.cachedDepth = nav.stack.size();
            ++nav.epoch;
        }
        runInTransition(playerId, parent.reopen());
        return true;
    }

    public void runInTransition(UUID playerId, Runnable action) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(action, "action");
        var session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return;
        var nav = session.getOrCreate(navKey);
        synchronized (nav) { nav.transitionDepth++; }
        try {
            action.run();
        } finally {
            finishTransition(session, nav);
        }
    }

    /** Keeps navigation alive only while the underlying operation owns the transition. */
    public CompletableFuture<Void> duringTransition(UUID playerId, Supplier<CompletableFuture<Void>> operation) {
        return transition(playerId, nav -> operation.get());
    }

    private CompletableFuture<Void> transition(UUID playerId, Function<PlayerNav, CompletableFuture<Void>> operation) {
        var session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return CompletableFuture.failedFuture(new CancellationException("Viewer disconnected"));
        var nav = session.getOrCreate(navKey);
        synchronized (nav) { nav.transitionDepth++; }
        try {
            var result = operation.apply(nav);
            result.whenComplete((value, failure) -> finishTransition(session, nav));
            return result;
        } catch (RuntimeException | Error failure) {
            finishTransition(session, nav);
            throw failure;
        }
    }

    private void finishTransition(AetherSession session, PlayerNav nav) {
        synchronized (nav) {
            if (--nav.transitionDepth == 0 && nav.stack.isEmpty()) session.remove(navKey, nav);
        }
    }

    /** Only the latest requested view may open. Commands with independent effects use duringTransition. */
    public <T> CompletableFuture<Void> openAfter(Player viewer, AetherScheduler scheduler,
                                                CompletableFuture<T> data, Consumer<T> open) {
        UUID id = viewer.getUniqueId();
        return transition(id, nav -> {
            long epoch;
            synchronized (nav) {
                epoch = ++nav.epoch;
            }
            return data.thenCompose(value -> {
                if (nav.epoch != epoch) return CompletableFuture.completedFuture(null);
                return scheduler.<Void>supplyOnEntity(viewer, () -> {
                    if (nav.epoch == epoch && nav == findNav(id)) open.accept(value);
                    return null;
                });
            });
        });
    }

    public boolean isInTransition(UUID playerId) {
        PlayerNav nav = findNav(playerId);
        if (nav == null) return false;
        synchronized (nav) { return nav.transitionDepth > 0; }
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
            ++nav.epoch;
        }
    }
}

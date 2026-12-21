package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Per-player menu navigation stack supporting {@link #push}, {@link #replace}, {@link #back},
 * {@link #closeAll}, and {@code backOnEsc} with monotonic epoch guards preventing stale deferred
 * reopens from clobbering newer menus. Never mutates reusable {@link MenuScreen} instances.
 */
@TickThreadOnly
public final class MenuNavigator {

    interface OpenBridge {
        @Nullable MenuSession open(MenuScreen screen, Runnable onUnexpectedClose);
        void deferToEntity(Runnable task);
        void closeCurrent(@Nullable MenuSession current);
    }

    private final Deque<Supplier<MenuScreen>> stack = new ArrayDeque<>();
    private final OpenBridge bridge;
    private boolean backOnEsc;
    private boolean transitioning;
    private long navigationEpoch;
    private @Nullable MenuSession currentSession;
    private @Nullable Runnable onSessionEnd;

    public MenuNavigator(Player player, AetherScheduler scheduler) {
        this(new LiveBridge(
                Objects.requireNonNull(player, "player"),
                Objects.requireNonNull(scheduler, "scheduler")
        ));
    }

    MenuNavigator(OpenBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    public MenuNavigator backOnEsc(boolean enabled) {
        this.backOnEsc = enabled;
        return this;
    }

    public MenuNavigator onSessionEnd(@Nullable Runnable onSessionEnd) {
        this.onSessionEnd = onSessionEnd;
        return this;
    }

    public @Nullable MenuSession push(Supplier<MenuScreen> screenFactory) {
        Objects.requireNonNull(screenFactory, "screenFactory");
        stack.push(screenFactory);
        return openTop();
    }

    public @Nullable MenuSession replace(Supplier<MenuScreen> screenFactory) {
        Objects.requireNonNull(screenFactory, "screenFactory");
        if (!stack.isEmpty()) stack.pop();
        stack.push(screenFactory);
        return openTop();
    }

    public boolean back() {
        if (stack.size() <= 1) {
            closeAll();
            return false;
        }
        stack.pop();
        openTop();
        return true;
    }

    public @Nullable MenuSession reopenCurrent() {
        return stack.isEmpty() ? null : openTop();
    }

    public void closeAll() {
        boolean hadSession = !stack.isEmpty() || currentSession != null;
        navigationEpoch++;
        stack.clear();
        MenuSession active = currentSession;
        currentSession = null;
        transitioning = true;
        try {
            bridge.closeCurrent(active);
        } finally {
            transitioning = false;
        }
        if (hadSession && onSessionEnd != null) onSessionEnd.run();
    }

    public int depth() { return stack.size(); }
    public boolean canGoBack() { return stack.size() > 1; }
    public @Nullable MenuSession currentSession() { return currentSession; }

    private @Nullable MenuSession openTop() {
        Supplier<MenuScreen> factory = stack.peek();
        if (factory == null) return null;
        long expectedEpoch = ++navigationEpoch;
        MenuScreen screen = Objects.requireNonNull(factory.get(), "screenFactory returned null");
        MenuSession opened;
        transitioning = true;
        try {
            opened = bridge.open(screen, () -> handleUnexpectedClose(expectedEpoch));
            currentSession = opened;
            if (opened == null) stack.clear();
        } finally {
            transitioning = false;
        }
        if (opened == null && onSessionEnd != null) onSessionEnd.run();
        return opened;
    }

    private void handleUnexpectedClose(long closedEpoch) {
        if (transitioning || closedEpoch != navigationEpoch) return;
        currentSession = null;
        if (backOnEsc && stack.size() > 1) {
            stack.pop();
            long deferredEpoch = ++navigationEpoch;
            bridge.deferToEntity(() -> {
                if (navigationEpoch == deferredEpoch && !stack.isEmpty()) {
                    openTop();
                }
            });
            return;
        }
        navigationEpoch++;
        stack.clear();
        if (onSessionEnd != null) onSessionEnd.run();
    }

    private record LiveBridge(Player player, AetherScheduler scheduler) implements OpenBridge {
        @Override
        public @Nullable MenuSession open(MenuScreen screen, Runnable onUnexpectedClose) {
            return screen.open(player, ignored -> onUnexpectedClose.run());
        }

        @Override
        public void deferToEntity(Runnable task) {
            if (player.isOnline()) scheduler.deferOnEntity(player, task, null);
        }

        @Override
        public void closeCurrent(@Nullable MenuSession current) {
            if (current != null && !current.isClosed()) current.close();
        }
    }
}

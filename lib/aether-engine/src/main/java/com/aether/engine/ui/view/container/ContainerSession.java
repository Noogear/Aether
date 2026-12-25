package com.aether.engine.ui.view.container;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.internal.ViewActionRunner;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewHost;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.ui.view.internal.ViewState.DirtyLevel;
import com.aether.engine.ui.view.internal.ViewState;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Live flicker-free declarative container session coordinating container lifecycle,
 * {@link ViewNavHub} transitions, {@link MenuRefreshBus} subscriptions, and silent suspend/resume
 * across Paper Dialog prompts.
 */
@TickThreadOnly
public final class ContainerSession {

    private final Player viewer;
    private final ContainerView.Config config;
    private final ViewBridge bridge;
    private final ViewSourceStore sources;
    private final ViewState state;
    private final ContainerRenderer renderer;
    private final ViewActionRunner executor;
    private final ContainerRenderer.RenderHost renderHost;
    private @Nullable Registration busSubscription;
    private long sessionEpoch;
    private @Nullable MenuSession liveSession;
    private boolean suspended;
    private boolean closed;

    ContainerSession(Player viewer, ContainerView.Config config, ViewBridge bridge) {
        this.viewer = viewer;
        this.config = config;
        this.bridge = bridge;
        ViewNavHub hub = config.services().navHub();
        PrevSnapshot prev = hub != null ? hub.topSnapshot(viewer.getUniqueId()) : PrevSnapshot.EMPTY;
        this.sources = new ViewSourceStore(
                config.template().sourceIds(), config.sources(), viewer, bridge, () -> closed, this::onAsyncSourceReady
        );
        ViewState.ViewSpec spec = new ViewState.ViewSpec(
                config.template(), config.menuId(), config.initialLayout(), config.args(),
                config.initialVars(), config.services(), id -> layoutOf(id).kind()
        );
        this.state = new ViewState(viewer, spec, sources, prev, bridge::nanoTime);
        this.renderer = new ContainerRenderer(config, viewer, bridge, sources);
        this.executor = new ViewActionRunner(new HostAdapter(), bridge);
        this.renderHost = new RenderAdapter();
    }

    public Player viewer() { return viewer; }
    public String menuId() { return config.menuId(); }
    public String activeLayoutId() { return state.activeLayoutId(); }
    public int refreshCount() { return state.refreshCount(); }
    public boolean isClosed() { return closed; }
    public boolean isSuspended() { return suspended; }
    public @Nullable MenuSession menuSession() { return liveSession; }
    public Map<String, String> varsSnapshot() { return state.varsSnapshot(); }
    public @Nullable String var(String key) { return state.var(key); }
    public @Nullable QueryFilterState filterOf(String sourceId) { return sources.filterOf(sourceId); }
    public int pageOf(String sourceId) { return sources.pageOf(sourceId); }
    public int scrollOffsetOf(String sourceId) { return sources.scrollOffsetOf(sourceId); }

    public void refresh() {
        if (closed || suspended) return;
        state.markDirty(DirtyLevel.FULL_RELOAD, null);
        flushDirty();
    }

    public void close() { finishClose(false, true, true); }

    boolean start() {
        ViewNavHub hub = config.services().navHub();
        ViewNavHub.NavFrame frame = new ViewNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav);
        if (hub != null) {
            hub.push(viewer.getUniqueId(), frame);
            boolean[] opened = new boolean[1];
            hub.runInTransition(viewer.getUniqueId(), () -> opened[0] = openContainer(true));
            if (!opened[0]) {
                hub.popTop(viewer.getUniqueId(), frame);
                return false;
            }
            return true;
        }
        return openContainer(true);
    }

    private void armSlot(int slot, long windowMillis) {
        int prev = state.armSlot(slot, windowMillis);
        MenuLayout layout = activeLayout();
        if (prev >= 0) state.markDirty(DirtyLevel.SYMBOLS, new char[]{layout.symbolAt(prev)});
        state.markDirty(DirtyLevel.SYMBOLS, new char[]{layout.symbolAt(slot)});
    }

    private void flushDirty() {
        if (closed || suspended || liveSession == null || liveSession.isClosed() || !state.isDirty()) return;
        ViewState.DirtyDrain drained = state.drainDirty();
        if (drained.level() == DirtyLevel.FULL_RELOAD) {
            sources.reloadActive(config.template().activeSourceWindows(activeLayout()), state::viewContextFor);
        }
        renderLive(drained.level() == DirtyLevel.SYMBOLS ? drained.symbols() : null, drained.level() != DirtyLevel.SYMBOLS);
        syncNavSnapshot();
    }

    private void suspendForDialog() {
        if (closed || suspended) return;
        suspended = true;
        sessionEpoch++;
        syncNavSnapshot();
        detachSubscriptions();
        closeLiveSessionOnly();
    }

    private void resumeFromDialog() {
        if (closed || !suspended || !bridge.isOnline(viewer)) return;
        suspended = false;
        sessionEpoch++;
        openContainer(false);
    }

    private boolean goBack(boolean silent) {
        ViewNavHub hub = config.services().navHub();
        if (hub != null && hub.canGoBack(viewer.getUniqueId())) {
            MenuSession prevLive = liveSession;
            finishClose(silent, false, false);
            boolean reopened = hub.back(viewer.getUniqueId());
            if (!reopened && prevLive != null && !prevLive.isClosed()) prevLive.close();
            return reopened;
        }
        if (config.services().onBack() != null) {
            finishClose(silent, true, true);
            config.services().onBack().run();
            return true;
        }
        finishClose(silent, true, true);
        return false;
    }

    private void handleSlotClick(
            MenuClick click, @Nullable String sourceId, SlotSnapshot snap,
            @Nullable Entry entry, UiAction.Script script
    ) {
        if (closed || suspended) return;
        clearForeignArm(snap.raw());
        if (entry != null && entry.nativeClick() != null) {
            ViewNavHub hub = config.services().navHub();
            if (hub != null) {
                UUID id = viewer.getUniqueId();
                long beforeEpoch = hub.epoch(id);
                hub.runInTransition(id, () -> entry.nativeClick().accept(click));
                if (closed && hub.epoch(id) == beforeEpoch) hub.clear(id);
            } else {
                entry.nativeClick().accept(click);
            }
            flushDirty();
            return;
        }
        ActionProgram actions = script.resolve(click.action());
        if (!actions.isEmpty()) executor.executeClick(actions, click, sourceId, snap, entry);
        else flushDirty();
    }

    private void syncNavSnapshot() {
        ViewNavHub hub = config.services().navHub();
        if (hub != null && !closed) {
            hub.updateTop(viewer.getUniqueId(), new ViewNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav));
        }
    }

    private MenuLayout activeLayout() { return layoutOf(state.activeLayoutId()); }

    private MenuLayout layoutOf(String id) {
        return Objects.requireNonNull(config.template().layout(id), "Unknown layout: " + id);
    }

    private void clearForeignArm(int clickedSlot) {
        int prevArmed = state.armedSlot();
        if (prevArmed >= 0 && prevArmed != clickedSlot) {
            char prevSym = activeLayout().symbolAt(prevArmed);
            state.disarmQuietly();
            state.markDirty(DirtyLevel.SYMBOLS, new char[]{prevSym});
        }
    }

    private void onAsyncSourceReady() {
        if (!closed && !suspended && liveSession != null && !liveSession.isClosed()) renderLive(null, true);
    }

    private void reopenFromNav() {
        if (!bridge.isOnline(viewer)) return;
        closed = false;
        suspended = false;
        sessionEpoch++;
        openContainer(true);
    }

    private boolean openContainer(boolean fireOpenEvent) {
        MenuLayout layout = activeLayout();
        sources.reloadActive(config.template().activeSourceWindows(layout), state::viewContextFor);
        Component initialTitle = renderer.resetFrameAndRenderTitle(layout.size(), renderHost);
        MenuScreen screen = MenuScreen.create(layout.kind(), initialTitle)
                .clickThrottleMillis(config.template().minClickDelayMs());
        if (config.services().scheduler() != null) screen.scheduler(config.services().scheduler());
        long expectedEpoch = ++sessionEpoch;
        MenuSession opened = bridge.open(viewer, screen, () -> handleUnexpectedClose(expectedEpoch));
        if (opened == null) return false;
        liveSession = opened;
        attachSubscriptions(opened);
        renderLive(null, false);
        if (fireOpenEvent && !config.template().events().open().isEmpty()) {
            executor.executeLifecycle(config.template().events().open(), false);
        }
        return true;
    }

    private void handleUnexpectedClose(long closedEpoch) {
        if (closed || suspended || closedEpoch != sessionEpoch) return;
        ViewNavHub hub = config.services().navHub();
        if (hub != null && hub.isInTransition(viewer.getUniqueId())) {
            finishClose(true, false, false);
            return;
        }
        liveSession = null;
        if (config.template().options().backOnEsc() && state.canGoBack()) {
            scheduleEscBack(hub);
            return;
        }
        finishClose(false, true, true);
    }

    private void scheduleEscBack(@Nullable ViewNavHub hub) {
        long expectedNavEpoch = hub != null ? hub.bumpEpoch(viewer.getUniqueId()) : 0L;
        closed = true;
        detachSubscriptions();
        bridge.deferOnEntity(viewer, () -> {
            if (!bridge.isOnline(viewer)) return;
            if (hub != null && hub.epoch(viewer.getUniqueId()) != expectedNavEpoch) return;
            if (hub != null) hub.back(viewer.getUniqueId());
            else if (config.services().onBack() != null) config.services().onBack().run();
        });
    }

    private void finishClose(boolean silent, boolean clearNav, boolean closeLive) {
        if (closed) return;
        closed = true;
        suspended = false;
        sessionEpoch++;
        detachSubscriptions();
        if (closeLive) closeLiveSessionOnly();
        else liveSession = null;
        if (clearNav && config.services().navHub() != null) config.services().navHub().clear(viewer.getUniqueId());
        if (!silent && !config.template().events().close().isEmpty()) {
            executor.executeLifecycle(config.template().events().close(), true);
        }
    }

    private void renderLive(char @Nullable [] onlySymbols, boolean allowTitleUpdate) {
        MenuSession live = liveSession;
        if (live == null || live.isClosed()) return;
        state.incrementRefreshCount();
        renderer.renderFrame(live, activeLayout(), onlySymbols, allowTitleUpdate, renderHost);
    }

    private void closeLiveSessionOnly() {
        MenuSession live = liveSession;
        liveSession = null;
        if (live != null && !live.isClosed()) live.close();
    }

    private void attachSubscriptions(MenuSession opened) {
        if (config.refreshTopics().isEmpty()) return;
        MenuRefreshBus bus = config.services().refreshBus();
        var sched = config.services().scheduler();
        if (bus == null || sched == null) {
            throw new IllegalStateException("Menu '" + config.menuId() + "' declares refreshTopics without MenuRefreshBus and AetherScheduler");
        }
        busSubscription = bus.subscribe(opened, config.refreshTopics(), this::refresh, sched);
    }

    private void detachSubscriptions() {
        if (busSubscription != null) busSubscription.close();
        busSubscription = null;
    }

    private final class RenderAdapter implements ContainerRenderer.RenderHost {
        @Override public String activeLayoutId() { return state.activeLayoutId(); }
        @Override public boolean isArmed(int slot) { return state.isArmed(slot); }
        @Override public void beginFrame() { state.beginFrameSnapshot(); }
        @Override public void endFrame() { state.endFrameSnapshot(); }
        @Override public ExecutionContext executionContext(@Nullable String src, @Nullable SlotSnapshot snap, @Nullable Entry entry) {
            return state.executionContext(src, snap, entry, null);
        }
        @Override public TextParams paramsFor(@Nullable String src, @Nullable SlotSnapshot snap, @Nullable Entry entry) {
            return state.paramsFor(src, snap, entry, null);
        }
        @Override public void handleSlotClick(
                MenuClick click, @Nullable String src, SlotSnapshot snap, @Nullable Entry entry, UiAction.Script script
        ) { ContainerSession.this.handleSlotClick(click, src, snap, entry, script); }
    }

    private final class HostAdapter implements ViewHost {
        @Override public ViewState state() { return state; }
        @Override public ViewSourceStore sources() { return sources; }
        @Override public long sessionEpoch() { return sessionEpoch; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isSuspended() { return suspended; }
        @Override public boolean isLiveContainerReplaced() { return liveSession != null && liveSession.isClosed() && !suspended; }
        @Override public @Nullable Runnable captureContainerCloser() {
            MenuSession prev = liveSession;
            return prev == null ? null : () -> { if (!prev.isClosed()) prev.close(); };
        }
        @Override public void onLayoutSwitched() { renderer.invalidateStatic(activeLayout().size()); }
        @Override public void armSlot(int slot, long windowMillis) { ContainerSession.this.armSlot(slot, windowMillis); }
        @Override public void flushDirty() { ContainerSession.this.flushDirty(); }
        @Override public boolean goBack(boolean silent) { return ContainerSession.this.goBack(silent); }
        @Override public void closeTerminal(boolean silent, boolean clearNav) { finishClose(silent, clearNav, true); }
        @Override public void detachForTransition(boolean silent) { finishClose(silent, false, false); }
        @Override public void suspendForDialog() { ContainerSession.this.suspendForDialog(); }
        @Override public void resumeFromDialog() { ContainerSession.this.resumeFromDialog(); }
        @Override public void syncNavSnapshot() { ContainerSession.this.syncNavSnapshot(); }
    }
}

package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.DeclarativeParams.SlotSnapshot;
import com.aether.engine.ui.view.DeclarativeState.DirtyLevel;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import com.aether.engine.ui.view.MenuDataSource.PrevMenuSnapshot;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Live flicker-free declarative menu session coordinating container lifecycle, {@link MenuNavHub}
 * navigation transitions, {@link MenuRefreshBus} subscriptions, and silent suspend/resume across
 * Paper Dialog prompts.
 */
@TickThreadOnly
public final class DeclarativeSession implements DeclarativeRenderer.RenderHost, DeclarativeViewHost {

    private final Player viewer;
    private final DeclarativeMenu.Config config;
    private final DeclarativeBridge bridge;
    private final DeclarativeSourceStore sources;
    private final DeclarativeState state;
    private final DeclarativeRenderer renderer;
    private final DeclarativeActionExecutor executor;
    private final List<Registration> busSubscriptions = new ArrayList<>();
    private long sessionEpoch;
    private @Nullable MenuSession liveSession;
    private boolean suspended;
    private boolean closed;

    DeclarativeSession(Player viewer, DeclarativeMenu.Config config, DeclarativeBridge bridge) {
        this.viewer = viewer;
        this.config = config;
        this.bridge = bridge;
        MenuNavHub hub = config.services().navHub();
        PrevMenuSnapshot prev = hub != null ? hub.topSnapshot(viewer.getUniqueId()) : PrevMenuSnapshot.EMPTY;
        this.sources = new DeclarativeSourceStore(
                config.template().sourceIds(), config.sources(), viewer, bridge, () -> closed, this::onAsyncSourceReady
        );
        this.state = DeclarativeState.forChest(viewer, config, sources, prev, bridge::nanoTime);
        this.renderer = new DeclarativeRenderer(config, viewer, bridge, sources);
        this.executor = new DeclarativeActionExecutor(this, bridge);
    }

    @Override public Player viewer() { return viewer; }
    public String menuId() { return config.menuId(); }
    @Override public String activeLayoutId() { return state.activeLayoutId(); }
    public int refreshCount() { return state.refreshCount(); }
    @Override public boolean isClosed() { return closed; }
    @Override public boolean isSuspended() { return suspended; }
    @Override public boolean isDialogView() { return false; }
    @Override public boolean isLiveContainerReplaced() { return liveSession != null && liveSession.isClosed() && !suspended; }
    @Override public @Nullable Runnable captureContainerCloser() {
        MenuSession prev = liveSession;
        return prev == null ? null : () -> { if (!prev.isClosed()) prev.close(); };
    }
    public @Nullable MenuSession menuSession() { return liveSession; }
    public Map<String, String> varsSnapshot() { return state.varsSnapshot(); }
    public @Nullable String var(String key) { return state.var(key); }
    public @Nullable QueryFilterState filterOf(String sourceId) { return sources.filterOf(sourceId); }
    public int pageOf(String sourceId) { return sources.pageOf(sourceId); }
    @Override public boolean isArmed(int slot) { return state.isArmed(slot); }
    @Override public DeclarativeMenu.Services services() { return config.services(); }
    @Override public long sessionEpoch() { return sessionEpoch; }

    boolean start() {
        MenuNavHub hub = config.services().navHub();
        if (hub != null) {
            hub.push(viewer.getUniqueId(), new MenuNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav));
        }
        if (!openContainer(true)) {
            if (hub != null) hub.clear(viewer.getUniqueId());
            return false;
        }
        return true;
    }

    /** Triggers a full reload and redraw of the active layout. */
    public void refresh() {
        if (closed || suspended) return;
        state.markDirty(DirtyLevel.FULL_RELOAD, null);
        flushDirty();
    }

    @Override public void markDirty(DirtyLevel level, char @Nullable [] symbols) { state.markDirty(level, symbols); }
    @Override public void setVar(String key, String value, boolean untrusted) { state.setVar(key, value, untrusted); }
    @Override public void toggleVar(String key) { state.toggleVar(key); }
    @Override public void incVar(String key, double d, boolean intStep, double min, double max) { state.incVar(key, d, intStep, min, max); }
    @Override public void armSlot(int slot, long windowMillis) { state.armSlot(slot, windowMillis); }

    @Override
    public void switchLayout(String tabId) {
        if (state.switchLayout(tabId)) {
            renderer.invalidateStatic(state.activeChestLayout().size());
        }
    }

    @Override
    public void navigatePage(@Nullable String explicitSrc, MenuAction.PageOp op, int exactPage) {
        if (sources.navigatePage(state.resolveSourceId(explicitSrc), op, exactPage)) {
            state.disarmQuietly();
            state.markDirty(DirtyLevel.FULL_RELOAD, null);
        }
    }

    @Override
    public void applyFilter(@Nullable String explicitSrc, MenuAction.FilterOp op, @Nullable String key, @Nullable String val) {
        if (sources.applyFilter(state.resolveSourceId(explicitSrc), op, key, val)) {
            state.disarmQuietly();
            state.markDirty(DirtyLevel.FULL_RELOAD, null);
        }
    }

    @Override
    public void flushDirty() {
        if (closed || suspended || liveSession == null || liveSession.isClosed() || !state.isDirty()) return;
        DeclarativeState.DirtyDrain drained = state.drainDirty();
        if (drained.level() == DirtyLevel.FULL_RELOAD) {
            sources.reloadActiveLayout(config.template(), state.activeChestLayout(), state::viewContextFor);
        }
        renderLive(drained.level() == DirtyLevel.SYMBOLS ? drained.symbols() : null, drained.level() != DirtyLevel.SYMBOLS);
        syncNavSnapshot();
    }

    @Override
    public void suspendForDialog() {
        if (closed || suspended) return;
        suspended = true;
        sessionEpoch++;
        syncNavSnapshot();
        detachSubscriptions();
        closeLiveSessionOnly();
    }

    @Override
    public void resumeFromDialog() {
        if (closed || !suspended || !bridge.isOnline(viewer)) return;
        suspended = false;
        sessionEpoch++;
        openContainer(false);
    }

    @Override public void closeTerminal(boolean silent, boolean clearNav) { finishClose(silent, clearNav, true); }
    @Override public void detachForTransition(boolean silent) { finishClose(silent, false, false); }

    @Override
    public boolean goBack(boolean silent) {
        MenuNavHub hub = config.services().navHub();
        if (hub != null && hub.canGoBack(viewer.getUniqueId())) {
            MenuSession prevLive = liveSession;
            detachForTransition(silent);
            boolean reopened = hub.back(viewer.getUniqueId());
            if (!reopened && prevLive != null && !prevLive.isClosed()) prevLive.close();
            return reopened;
        }
        if (config.services().onBack() != null) {
            closeTerminal(silent, true);
            config.services().onBack().run();
            return true;
        }
        closeTerminal(silent, true);
        return false;
    }

    @Override
    public void handleSlotClick(
            MenuClick click, @Nullable String sourceId, SlotSnapshot snap,
            @Nullable MenuItemEntry entry, MenuAction.Script script
    ) {
        if (closed || suspended) return;
        state.clearForeignArm(snap.raw());
        if (entry != null && entry.nativeClick() != null) {
            entry.nativeClick().accept(click);
            flushDirty();
            return;
        }
        List<MenuAction> actions = script.resolve(click.action());
        if (!actions.isEmpty()) {
            executor.executeClick(actions, click, sourceId, snap, entry);
        } else {
            flushDirty();
        }
    }

    @Override
    public DeclarativeParams paramsFor(
            @Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable MenuItemEntry entry
    ) {
        return state.paramsFor(sourceId, slot, entry, null);
    }

    @Override
    public DeclarativeParams paramsFor(
            @Nullable String sourceId, @Nullable SlotSnapshot slot,
            @Nullable MenuItemEntry entry, @Nullable MenuClick click
    ) {
        return state.paramsFor(sourceId, slot, entry, click);
    }

    @Override
    public MenuCondition.EvalContext conditionContext(DeclarativeParams params) {
        return new MenuCondition.EvalContext(
                config.services().placeholders(), viewer, params, config.services().permissionChecker()
        );
    }

    @Override
    public void syncNavSnapshot() {
        MenuNavHub hub = config.services().navHub();
        if (hub != null && !closed) {
            hub.updateTop(viewer.getUniqueId(), new MenuNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav));
        }
    }

    private void onAsyncSourceReady() {
        if (!closed && !suspended && liveSession != null && !liveSession.isClosed()) {
            renderLive(null, true);
        }
    }

    private void reopenFromNav() {
        if (!bridge.isOnline(viewer)) return;
        closed = false;
        suspended = false;
        sessionEpoch++;
        openContainer(true);
    }

    private boolean openContainer(boolean fireOpenEvent) {
        MenuLayout layout = state.activeChestLayout();
        sources.reloadActiveLayout(config.template(), layout, state::viewContextFor);
        Component initialTitle = renderer.resetFrameAndRenderTitle(layout.size(), this);
        MenuScreen screen = MenuScreen.create(layout.kind(), initialTitle)
                .clickThrottleMillis(config.template().minClickDelayMs());
        if (config.services().scheduler() != null) {
            screen.scheduler(config.services().scheduler());
        }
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
        MenuNavHub hub = config.services().navHub();
        if (hub != null && hub.isInTransition(viewer.getUniqueId())) return;
        liveSession = null;
        if (config.template().options().backOnEsc() && state.canGoBack()) {
            scheduleEscBack(hub);
            return;
        }
        closeTerminal(false, true);
    }

    private void scheduleEscBack(@Nullable MenuNavHub hub) {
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
        if (clearNav && config.services().navHub() != null) {
            config.services().navHub().clear(viewer.getUniqueId());
        }
        if (!silent && !config.template().events().close().isEmpty()) {
            executor.executeLifecycle(config.template().events().close(), true);
        }
    }

    private void renderLive(char @Nullable [] onlySymbols, boolean allowTitleUpdate) {
        MenuSession live = liveSession;
        if (live == null || live.isClosed()) return;
        state.incrementRefreshCount();
        renderer.renderFrame(live, state.activeChestLayout(), onlySymbols, allowTitleUpdate, this);
    }

    private void closeLiveSessionOnly() {
        MenuSession live = liveSession;
        liveSession = null;
        if (live != null && !live.isClosed()) live.close();
    }

    private void attachSubscriptions(MenuSession opened) {
        MenuRefreshBus bus = config.services().refreshBus();
        var sched = config.services().scheduler();
        if (bus == null || sched == null || config.refreshTopics().isEmpty()) return;
        for (Key topic : config.refreshTopics()) {
            busSubscriptions.add(bus.subscribe(opened, topic, this::refresh, sched));
        }
    }

    private void detachSubscriptions() {
        for (int i = 0, n = busSubscriptions.size(); i < n; i++) {
            busSubscriptions.get(i).close();
        }
        busSubscriptions.clear();
    }
}

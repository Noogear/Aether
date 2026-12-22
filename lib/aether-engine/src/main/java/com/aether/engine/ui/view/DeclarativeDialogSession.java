package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.DeclarativeParams.SlotSnapshot;
import com.aether.engine.ui.view.DeclarativeState.DirtyLevel;
import com.aether.engine.ui.view.DialogTemplate.AfterAction;
import com.aether.engine.ui.view.DialogTemplate.Page;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import com.aether.engine.ui.view.MenuDataSource.PrevMenuSnapshot;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Live declarative Paper 26.3 Dialog session sharing {@link DeclarativeState},
 * {@link DeclarativeSourceStore}, {@link DeclarativeActionExecutor}, and {@link MenuNavHub}
 * with Chest menus while preserving form drafts across seamless re-renders.
 */
@TickThreadOnly
public final class DeclarativeDialogSession implements DeclarativeViewHost {

    private final Player viewer;
    private final DeclarativeDialog.Config config;
    private final DeclarativeBridge bridge;
    private final DeclarativeSourceStore sources;
    private final DeclarativeState state;
    private final DeclarativeDialogRenderer renderer;
    private final DeclarativeActionExecutor executor;
    private long sessionEpoch;
    private long lastClickNanos;
    private boolean suspended;
    private boolean closed;
    private @Nullable DialogFrame currentFrame;

    DeclarativeDialogSession(Player viewer, DeclarativeDialog.Config config, DeclarativeBridge bridge) {
        this.viewer = viewer;
        this.config = config;
        this.bridge = bridge;
        MenuNavHub hub = config.services().navHub();
        PrevMenuSnapshot prev = hub != null ? hub.topSnapshot(viewer.getUniqueId()) : PrevMenuSnapshot.EMPTY;
        this.sources = new DeclarativeSourceStore(
                config.template().sourceIds(), config.sources(), viewer, bridge, () -> closed, this::onAsyncSourceReady
        );
        this.state = DeclarativeState.forDialog(viewer, config, sources, prev, bridge::nanoTime);
        this.renderer = new DeclarativeDialogRenderer(config, viewer, bridge, sources);
        this.executor = new DeclarativeActionExecutor(this, bridge);
    }

    @Override public Player viewer() { return viewer; }
    public String menuId() { return config.menuId(); }
    public String activeLayoutId() { return state.activeLayoutId(); }
    public int refreshCount() { return state.refreshCount(); }
    @Override public DeclarativeMenu.Services services() { return config.services(); }
    @Override public long sessionEpoch() { return sessionEpoch; }
    @Override public boolean isClosed() { return closed; }
    @Override public boolean isSuspended() { return suspended; }
    @Override public boolean isDialogView() { return true; }
    public Map<String, String> varsSnapshot() { return state.varsSnapshot(); }
    public Map<String, String> inputsSnapshot() { return state.inputsSnapshot(); }
    public @Nullable String var(String key) { return state.var(key); }
    public int pageOf(String sourceId) { return sources.pageOf(sourceId); }
    public @Nullable QueryFilterState filterOf(String sourceId) { return sources.filterOf(sourceId); }
    @Nullable DialogFrame currentFrame() { return currentFrame; }

    boolean start() {
        MenuNavHub hub = config.services().navHub();
        if (hub != null) {
            hub.push(viewer.getUniqueId(), new MenuNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav));
        }
        present(true, true);
        return !closed;
    }

    public void refresh() {
        if (closed || suspended) return;
        state.markDirty(DirtyLevel.FULL_RELOAD, null);
        flushDirty();
    }

    @Override public void switchLayout(String tabId) { state.switchLayout(tabId); }
    @Override public void markDirty(DirtyLevel level, char @Nullable [] symbols) { state.markDirty(level, symbols); }
    @Override public void setVar(String key, String value, boolean untrusted) { state.setVar(key, value, untrusted); }
    @Override public void toggleVar(String key) { state.toggleVar(key); }
    @Override public void incVar(String key, double d, boolean intStep, double min, double max) { state.incVar(key, d, intStep, min, max); }

    @Override
    public void navigatePage(@Nullable String explicitSrc, MenuAction.PageOp op, int exactPage) {
        if (sources.navigatePage(state.resolveSourceId(explicitSrc), op, exactPage)) {
            state.markDirty(DirtyLevel.FULL_RELOAD, null);
        }
    }

    @Override
    public void applyFilter(@Nullable String explicitSrc, MenuAction.FilterOp op, @Nullable String key, @Nullable String val) {
        if (sources.applyFilter(state.resolveSourceId(explicitSrc), op, key, val)) {
            state.markDirty(DirtyLevel.FULL_RELOAD, null);
        }
    }

    @Override
    public void flushDirty() {
        if (closed || suspended || !state.isDirty()) return;
        DeclarativeState.DirtyDrain drained = state.drainDirty();
        present(drained.level() == DirtyLevel.FULL_RELOAD, false);
        syncNavSnapshot();
    }

    @Override
    public boolean goBack(boolean silent) {
        MenuNavHub hub = config.services().navHub();
        if (hub != null && hub.canGoBack(viewer.getUniqueId())) {
            detachForTransition(silent);
            boolean reopened = hub.back(viewer.getUniqueId());
            if (!reopened) bridge.closeDialog(viewer);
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
    public void closeTerminal(boolean silent, boolean clearNav) {
        if (closed) return;
        closed = true;
        suspended = false;
        sessionEpoch++;
        currentFrame = null;
        if (clearNav && config.services().navHub() != null) config.services().navHub().clear(viewer.getUniqueId());
        bridge.closeDialog(viewer);
        if (!silent && !config.template().events().close().isEmpty()) {
            executor.executeLifecycle(config.template().events().close(), true);
        }
    }

    @Override
    public void detachForTransition(boolean silent) {
        if (closed) return;
        closed = true;
        suspended = false;
        sessionEpoch++;
        currentFrame = null;
        if (!silent && !config.template().events().close().isEmpty()) {
            executor.executeLifecycle(config.template().events().close(), true);
        }
    }

    @Override
    public void suspendForDialog() {
        if (closed || suspended) return;
        suspended = true;
        sessionEpoch++;
        syncNavSnapshot();
    }

    @Override
    public void resumeFromDialog() {
        if (closed || !suspended || !bridge.isOnline(viewer)) return;
        suspended = false;
        sessionEpoch++;
        present(true, false);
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

    private void onButtonClick(
            long frameEpoch, String buttonId, boolean isCancelSlot, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable MenuItemEntry entry,
            List<MenuAction> actions, Map<String, String> submittedInputs
    ) {
        bridge.runOnEntity(viewer, () -> handleClickOnEntity(
                frameEpoch, isCancelSlot, sourceId, snap, entry, actions, submittedInputs
        ));
    }

    private void handleClickOnEntity(
            long frameEpoch, boolean isCancelSlot, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable MenuItemEntry entry,
            List<MenuAction> actions, Map<String, String> submittedInputs
    ) {
        if (closed || suspended || frameEpoch != sessionEpoch) return;
        if (isClickThrottled()) {
            reopenIfAwaitingResponse(currentFrame);
            return;
        }
        state.putInputs(submittedInputs);
        if (handleCancelSlot(isCancelSlot, actions)) return;
        DialogFrame beforeFrame = currentFrame;
        boolean viewChanged = executor.executeClick(actions, null, sourceId, snap, entry);
        if (!closed && !suspended && !viewChanged) finishClickTransition(beforeFrame);
    }

    private boolean isClickThrottled() {
        long now = bridge.nanoTime();
        long minNanos = TimeUnit.MILLISECONDS.toNanos(config.template().options().minClickDelayMs());
        if (minNanos > 0L && lastClickNanos != 0L && now - lastClickNanos < minNanos) return true;
        lastClickNanos = now;
        return false;
    }

    private boolean handleCancelSlot(boolean isCancelSlot, List<MenuAction> actions) {
        if (!isCancelSlot) return false;
        if (!config.template().events().cancel().isEmpty()) {
            executor.executeLifecycle(config.template().events().cancel(), false);
            if (closed || suspended) return true;
        }
        if (actions.isEmpty() && config.template().options().backOnEsc()) {
            goBack(false);
            return true;
        }
        return false;
    }

    private void finishClickTransition(@Nullable DialogFrame beforeFrame) {
        if (currentFrame != beforeFrame || beforeFrame == null) return;
        if (beforeFrame.afterAction() == AfterAction.WAIT_FOR_RESPONSE) present(false, false);
        else if (beforeFrame.afterAction() == AfterAction.CLOSE) closeTerminal(false, true);
    }

    private void reopenIfAwaitingResponse(@Nullable DialogFrame frame) {
        if (frame != null && frame.afterAction() == AfterAction.WAIT_FOR_RESPONSE) present(false, false);
    }

    private void onAsyncSourceReady() {
        if (!closed && !suspended && state.activeDialogPage().inputs().isEmpty()) present(false, false);
    }

    private void reopenFromNav() {
        if (!bridge.isOnline(viewer)) return;
        closed = false;
        suspended = false;
        sessionEpoch++;
        present(true, true);
    }

    private void present(boolean reloadSources, boolean fireOpenEvent) {
        Page page = state.activeDialogPage();
        if (reloadSources) sources.reloadActive(page.activeSourcePageSizes(), state::viewContextFor);
        long epoch = ++sessionEpoch;
        state.incrementRefreshCount();
        currentFrame = renderer.render(state.activeLayoutId(), page, epoch, state.inputsSnapshot(), this, this::onButtonClick);
        bridge.showDialogFrame(viewer, currentFrame);
        if (fireOpenEvent && !config.template().events().open().isEmpty()) {
            executor.executeLifecycle(config.template().events().open(), false);
        }
    }
}

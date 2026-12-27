package com.aether.engine.ui.view.dialog;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ExecutionContext;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.internal.ViewActionRunner;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewHost;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.ui.view.internal.ViewState;
import com.aether.engine.ui.view.internal.ViewState.DirtyLevel;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.dialog.DialogTemplate.AfterAction;
import com.aether.engine.ui.view.dialog.DialogTemplate.Page;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Live declarative Paper 26.3 Dialog session sharing navigation, data sources, state, and action
 * execution with container views while preserving form drafts across seamless re-renders.
 */
@TickThreadOnly
public final class DialogSession {

    private final Player viewer;
    private final DialogView.Config config;
    private final ViewBridge bridge;
    private final DialogView.Presenter presenter;
    private final ViewSourceStore sources;
    private final ViewState state;
    private final DialogRenderer renderer;
    private final ViewActionRunner executor;
    private long sessionEpoch;
    private long lastClickNanos;
    private boolean suspended;
    private boolean closed;
    private @Nullable DialogFrame currentFrame;

    DialogSession(Player viewer, DialogView.Config config, ViewBridge bridge, DialogView.Presenter presenter) {
        this.viewer = viewer;
        this.config = config;
        this.bridge = bridge;
        this.presenter = presenter;
        ViewNavHub hub = config.services().navHub();
        PrevSnapshot prev = hub != null ? hub.topSnapshot(viewer.getUniqueId()) : PrevSnapshot.EMPTY;
        this.sources = new ViewSourceStore(
                config.template().sourceIds(), config.sources(), viewer, bridge, () -> closed, this::onAsyncSourceReady
        );
        ViewState.ViewSpec spec = new ViewState.ViewSpec(
                config.template(), config.menuId(), config.initialLayout(), config.args(),
                config.initialVars(), config.services(), null
        );
        this.state = new ViewState(viewer, spec, sources, prev, bridge::nanoTime);
        this.renderer = new DialogRenderer(config, viewer, bridge, sources);
        this.executor = new ViewActionRunner(new HostAdapter(), bridge);
    }

    public Player viewer() { return viewer; }
    public String menuId() { return config.menuId(); }
    public String activeLayoutId() { return state.activeLayoutId(); }
    public int refreshCount() { return state.refreshCount(); }
    public boolean isClosed() { return closed; }
    public boolean isSuspended() { return suspended; }
    public Map<String, String> varsSnapshot() { return state.varsSnapshot(); }
    public Map<String, String> inputsSnapshot() { return state.inputsSnapshot(); }
    public @Nullable String var(String key) { return state.var(key); }
    public int pageOf(String sourceId) { return sources.pageOf(sourceId); }
    public int scrollOffsetOf(String sourceId) { return sources.scrollOffsetOf(sourceId); }
    public @Nullable QueryFilterState filterOf(String sourceId) { return sources.filterOf(sourceId); }
    @Nullable DialogFrame currentFrame() { return currentFrame; }

    public void refresh() {
        if (closed || suspended) return;
        state.markDirty(DirtyLevel.FULL_RELOAD, null);
        flushDirty();
    }

    public void close() { closeTerminal(false, true); }

    boolean start() {
        ViewNavHub hub = config.services().navHub();
        if (hub != null) {
            ViewNavHub.NavFrame frame = new ViewNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav);
            hub.push(viewer.getUniqueId(), frame);
            hub.runInTransition(viewer.getUniqueId(), () -> present(true, true));
            if (closed) hub.popTop(viewer.getUniqueId(), frame);
            return !closed;
        }
        present(true, true);
        return !closed;
    }

    ExecutionContext executionContext(@Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable Entry entry) {
        return state.executionContext(sourceId, slot, entry, null);
    }

    TextParams paramsFor(@Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable Entry entry) {
        return state.paramsFor(sourceId, slot, entry, null);
    }

    private void flushDirty() {
        if (closed || suspended || !state.isDirty()) return;
        ViewState.DirtyDrain drained = state.drainDirty();
        present(drained.level() == DirtyLevel.FULL_RELOAD, false);
        syncNavSnapshot();
    }

    private boolean goBack(boolean silent) {
        ViewNavHub hub = config.services().navHub();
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

    private void closeTerminal(boolean silent, boolean clearNav) {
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

    private void detachForTransition(boolean silent) {
        if (closed) return;
        closed = true;
        suspended = false;
        sessionEpoch++;
        currentFrame = null;
        if (!silent && !config.template().events().close().isEmpty()) {
            executor.executeLifecycle(config.template().events().close(), true);
        }
    }

    private void suspendForDialog() {
        if (closed || suspended) return;
        suspended = true;
        sessionEpoch++;
        syncNavSnapshot();
    }

    private void resumeFromDialog() {
        if (closed || !suspended || !bridge.isOnline(viewer)) return;
        suspended = false;
        sessionEpoch++;
        present(true, false);
    }

    private void syncNavSnapshot() {
        ViewNavHub hub = config.services().navHub();
        if (hub != null && !closed) {
            hub.updateTop(viewer.getUniqueId(), new ViewNavHub.NavFrame(state.captureSnapshot(), this::reopenFromNav));
        }
    }

    private void onBodyClick(
            long frameEpoch, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry, ActionProgram actions
    ) {
        bridge.runOnEntity(viewer, () -> handleBodyClickOnEntity(frameEpoch, sourceId, snap, entry, actions));
    }

    private void handleBodyClickOnEntity(
            long frameEpoch, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry, ActionProgram actions
    ) {
        if (closed || suspended || frameEpoch != sessionEpoch) return;
        if (isClickThrottled()) return;
        executor.executeClick(actions, null, sourceId, snap, entry);
    }

    private void onButtonClick(
            long frameEpoch, String buttonId, boolean isCancelSlot, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry,
            ActionProgram actions, Map<String, String> submittedInputs
    ) {
        bridge.runOnEntity(viewer, () -> handleClickOnEntity(
                frameEpoch, isCancelSlot, sourceId, snap, entry, actions, submittedInputs
        ));
    }

    private void handleClickOnEntity(
            long frameEpoch, boolean isCancelSlot, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry,
            ActionProgram actions, Map<String, String> submittedInputs
    ) {
        if (closed || suspended || frameEpoch != sessionEpoch) return;
        if (isClickThrottled()) {
            reopenIfAwaitingResponse(Objects.requireNonNull(currentFrame));
            return;
        }
        state.putInputs(submittedInputs);
        if (handleCancelSlot(isCancelSlot, actions)) return;
        DialogFrame beforeFrame = Objects.requireNonNull(currentFrame);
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

    private boolean handleCancelSlot(boolean isCancelSlot, ActionProgram actions) {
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

    private void finishClickTransition(DialogFrame beforeFrame) {
        if (currentFrame != beforeFrame) return;
        if (beforeFrame.afterAction() == AfterAction.WAIT_FOR_RESPONSE) present(false, false);
        else if (beforeFrame.afterAction() == AfterAction.CLOSE) closeTerminal(false, true);
    }

    private void reopenIfAwaitingResponse(DialogFrame frame) {
        if (frame.afterAction() == AfterAction.WAIT_FOR_RESPONSE) present(false, false);
    }

    private Page activePage() {
        return Objects.requireNonNull(config.template().page(state.activeLayoutId()),
                "Unknown dialog layout: " + state.activeLayoutId());
    }

    private void onAsyncSourceReady() {
        if (!closed && !suspended && activePage().inputs().isEmpty()) present(false, false);
    }

    private void reopenFromNav() {
        if (!bridge.isOnline(viewer)) return;
        closed = false;
        suspended = false;
        sessionEpoch++;
        present(true, true);
    }

    private void present(boolean reloadSources, boolean fireOpenEvent) {
        Page page = activePage();
        if (reloadSources) sources.reloadActive(page.activeSourceWindows(), state::viewContextFor);
        long epoch = ++sessionEpoch;
        state.incrementRefreshCount();
        currentFrame = renderer.render(
                state.activeLayoutId(), page, epoch, state.inputsSnapshot(), this, this::onButtonClick, this::onBodyClick
        );
        presenter.show(viewer, currentFrame);
        if (fireOpenEvent && !config.template().events().open().isEmpty()) {
            executor.executeLifecycle(config.template().events().open(), false);
        }
    }

    private final class HostAdapter implements ViewHost {
        @Override public ViewState state() { return state; }
        @Override public ViewSourceStore sources() { return sources; }
        @Override public long sessionEpoch() { return sessionEpoch; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isSuspended() { return suspended; }
        @Override public boolean isDialogView() { return true; }
        @Override public void flushDirty() { DialogSession.this.flushDirty(); }
        @Override public boolean goBack(boolean silent) { return DialogSession.this.goBack(silent); }
        @Override public void closeTerminal(boolean silent, boolean clearNav) { DialogSession.this.closeTerminal(silent, clearNav); }
        @Override public void detachForTransition(boolean silent) { DialogSession.this.detachForTransition(silent); }
        @Override public void suspendForDialog() { DialogSession.this.suspendForDialog(); }
        @Override public void resumeFromDialog() { DialogSession.this.resumeFromDialog(); }
        @Override public void syncNavSnapshot() { DialogSession.this.syncNavSnapshot(); }
    }
}

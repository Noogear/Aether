package com.aether.engine.ui.view.internal;

import com.aether.engine.ui.view.internal.ViewParams.SlotSnapshot;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewCondition;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Engine-internal continuation-based action executor driving all 22 atomic {@link ViewAction}
 * types and structured {@link ViewAction.Branch} blocks across any {@link ViewHost}.
 */
public final class ViewActionExecutor {

    private record ExecCtx(
            @Nullable MenuClick click, @Nullable String sourceId,
            @Nullable SlotSnapshot slot, @Nullable Entry entry, boolean inCloseEvent
    ) {}

    private static final class RunState {
        final ExecCtx ctx;
        boolean returned;
        boolean viewChanged;
        boolean openedReplacementUi;
        boolean resumedFromDialog;

        RunState(ExecCtx ctx) { this.ctx = ctx; }
    }

    private final ViewHost session;
    private final ViewState viewState;
    private final ViewSourceStore sources;
    private final ViewBridge bridge;

    public ViewActionExecutor(ViewHost session, ViewBridge bridge) {
        this.session = session;
        this.viewState = session.state();
        this.sources = session.sources();
        this.bridge = bridge;
    }

    public boolean executeClick(
            List<ViewAction> actions, @Nullable MenuClick click, @Nullable String sourceId,
            @Nullable SlotSnapshot slot, @Nullable Entry entry
    ) {
        RunState state = new RunState(new ExecCtx(click, sourceId, slot, entry, false));
        runSegment(actions, 0, state, null);
        return state.viewChanged;
    }

    public void executeLifecycle(List<ViewAction> actions, boolean inCloseEvent) {
        RunState state = new RunState(new ExecCtx(null, null, null, null, inCloseEvent));
        runSegment(actions, 0, state, null);
    }

    private void runSegment(List<ViewAction> actions, int startIndex, RunState state, @Nullable Runnable after) {
        for (int i = startIndex, n = actions.size(); i < n; i++) {
            if (state.returned) break;
            ViewAction act = actions.get(i);
            int nextIndex = i + 1;
            if (act instanceof ViewAction.Delay delay) {
                finishSegmentPartial(state);
                scheduleDelay(delay.ticks(), () -> runSegment(actions, nextIndex, state, after));
                return;
            }
            if (act instanceof ViewAction.Prompt prompt) {
                launchPrompt(prompt, state, () -> runSegment(actions, nextIndex, state, after));
                return;
            }
            if (act instanceof ViewAction.Confirm confirm) {
                launchConfirm(confirm, state, () -> runSegment(actions, nextIndex, state, after));
                return;
            }
            if (act instanceof ViewAction.Branch branch) {
                if (runBranch(branch, actions, nextIndex, state, after)) return;
                continue;
            }
            executeSync(act, state);
        }
        if (after != null && !state.returned) {
            after.run();
            return;
        }
        finishContinuation(state);
    }

    private boolean runBranch(
            ViewAction.Branch branch, List<ViewAction> actions, int nextIndex, RunState state, @Nullable Runnable after
    ) {
        ViewParams params = currentParams(state);
        List<ViewAction> chosen = branch.condition().test(viewState.conditionContext(params))
                ? branch.actions() : branch.deny();
        if (chosen.isEmpty()) return false;
        runSegment(chosen, 0, state, () -> runSegment(actions, nextIndex, state, after));
        return true;
    }

    private void executeSync(ViewAction act, RunState state) {
        if (execCommandOrNav(act, state)) return;
        if (execSourceOrState(act, state)) return;
        execFeedback(act, state);
    }

    private boolean execCommandOrNav(ViewAction act, RunState state) {
        switch (act) {
            case ViewAction.PlayerCmd cmd -> execPlayerCommand(cmd, state);
            case ViewAction.ConsoleCmd cmd -> bridge.runConsoleCommand(ViewActionArgParsers.sanitizeCmd(evalPlain(cmd.command(), state)));
            case ViewAction.OpenView open -> execOpen(open, state);
            case ViewAction.SwitchLayout sw -> {
                if (viewState.switchLayout(evalPlain(sw.layoutId(), state).strip())) session.onLayoutSwitched();
            }
            case ViewAction.Back back -> {
                state.viewChanged = true;
                state.openedReplacementUi = session.goBack(back.silent());
            }
            case ViewAction.Close close -> {
                state.viewChanged = true;
                session.closeTerminal(close.silent(), true);
            }
            default -> { return false; }
        }
        return true;
    }

    private boolean execSourceOrState(ViewAction act, RunState state) {
        switch (act) {
            case ViewAction.Page page -> execPage(page, state);
            case ViewAction.Scroll scroll -> execScroll(scroll, state);
            case ViewAction.Filter filter -> execFilter(filter, state);
            case ViewAction.Refresh ref -> viewState.markDirty(
                    ref.isFull() ? ViewState.DirtyLevel.FULL_RELOAD : ViewState.DirtyLevel.SYMBOLS, ref.symbols());
            case ViewAction.Arm arm -> { if (state.ctx.slot() != null) session.armSlot(state.ctx.slot().raw(), arm.windowMillis()); }
            case ViewAction.SetVar set -> execSetVar(set, state);
            case ViewAction.ToggleVar tog -> viewState.toggleVar(tog.key());
            case ViewAction.IncVar inc -> viewState.incVar(inc.key(), inc.delta(), inc.integerStep(), inc.min(), inc.max());
            case ViewAction.Return ignored -> state.returned = true;
            default -> { return false; }
        }
        return true;
    }

    private void execSetVar(ViewAction.SetVar set, RunState state) {
        String value = set.mathExpr() != null
                ? set.mathExpr().formatValue(viewState.conditionContext(currentParams(state)))
                : evalPlain(set.value(), state);
        viewState.setVar(set.key(), value, false);
    }

    private void execFeedback(ViewAction act, RunState state) {
        switch (act) {
            case ViewAction.Message msg -> bridge.sendMessage(viewState.viewer(), evalComp(msg.text(), state));
            case ViewAction.ActionBar bar -> bridge.sendActionBar(viewState.viewer(), evalComp(bar.text(), state));
            case ViewAction.Title title -> bridge.showTitle(viewState.viewer(), evalComp(title.title(), state),
                    evalComp(title.subtitle(), state), title.fadeInTicks(), title.stayTicks(), title.fadeOutTicks());
            case ViewAction.Sound sound -> execSound(sound, state);
            default -> {}
        }
    }

    private void execPlayerCommand(ViewAction.PlayerCmd cmd, RunState state) {
        String resolved = ViewActionArgParsers.sanitizeCmd(evalPlain(cmd.command(), state));
        if (resolved.isEmpty()) return;
        Player viewer = viewState.viewer();
        Runnable run = () -> {
            ViewNavHub hub = viewState.services().navHub();
            long beforeNavEpoch = hub != null ? hub.epoch(viewer.getUniqueId()) : 0L;
            if (hub != null) hub.runInTransition(viewer.getUniqueId(), () -> bridge.runPlayerCommand(viewer, resolved));
            else bridge.runPlayerCommand(viewer, resolved);
            boolean openedNew = (hub != null && hub.epoch(viewer.getUniqueId()) != beforeNavEpoch)
                    || session.isLiveContainerReplaced();
            if (openedNew) {
                state.viewChanged = true;
                state.openedReplacementUi = true;
                session.detachForTransition(true);
            }
        };
        if (state.ctx.inCloseEvent()) bridge.deferOnEntity(viewer, run);
        else run.run();
    }

    private void execOpen(ViewAction.OpenView open, RunState state) {
        ViewCatalog catalog = viewState.services().catalog();
        if (catalog == null) return;
        String target = evalPlain(open.targetId(), state).strip();
        String layout = open.layoutId() != null ? evalPlain(open.layoutId(), state).strip() : null;
        Map<String, String> resolvedArgs = new LinkedHashMap<>(open.args().size());
        for (var e : open.args().entrySet()) resolvedArgs.put(e.getKey(), evalPlain(e.getValue(), state));
        session.syncNavSnapshot();
        Player viewer = viewState.viewer();
        Runnable prevCloser = session.captureContainerCloser();
        ViewNavHub hub = viewState.services().navHub();
        var perm = viewState.services().permissionChecker();
        boolean[] opened = new boolean[1];
        Runnable openCall = () -> opened[0] = catalog.open(viewer, target, layout, resolvedArgs, perm);
        if (hub != null) hub.runInTransition(viewer.getUniqueId(), openCall);
        else openCall.run();
        if (opened[0]) {
            state.viewChanged = true;
            state.openedReplacementUi = true;
            session.detachForTransition(open.silent());
            if (prevCloser != null) prevCloser.run();
            if (session.isDialogView()) {
                ViewTemplate targetTpl = catalog.viewTemplate(target);
                if (targetTpl != null && !targetTpl.isDialogOverlay()) bridge.closeDialog(viewer);
            }
        }
    }

    private void execPage(ViewAction.Page page, RunState state) {
        String src = viewState.resolveSourceId(page.sourceId() != null ? page.sourceId() : state.ctx.sourceId());
        int exact = 1;
        if (page.op() == ViewAction.PageOp.EXACT && page.pageExpr() != null) {
            Integer parsed = ViewCondition.parseStrictInt(evalPlain(page.pageExpr(), state).strip());
            if (parsed == null) return;
            exact = Math.max(1, parsed);
        }
        markSourceMutated(sources.navigatePage(src, page.op(), exact));
    }

    private void execScroll(ViewAction.Scroll scroll, RunState state) {
        String src = viewState.resolveSourceId(scroll.sourceId() != null ? scroll.sourceId() : state.ctx.sourceId());
        int step = 0;
        if (scroll.stepExpr() != null) {
            Integer parsed = ViewCondition.parseStrictInt(evalPlain(scroll.stepExpr(), state).strip());
            if (parsed == null || (scroll.op() == ViewAction.ScrollOp.EXACT ? parsed < 0 : parsed < 1)) return;
            step = parsed;
        }
        markSourceMutated(sources.scroll(src, scroll.op(), step));
    }

    private void execFilter(ViewAction.Filter filter, RunState state) {
        String src = viewState.resolveSourceId(filter.sourceId() != null ? filter.sourceId() : state.ctx.sourceId());
        String key = filter.key() != null ? evalPlain(filter.key(), state) : null;
        String val = filter.value() != null ? evalPlain(filter.value(), state) : null;
        markSourceMutated(sources.applyFilter(src, filter.op(), key, val));
    }

    private void markSourceMutated(boolean changed) {
        if (changed) {
            viewState.disarmQuietly();
            viewState.markDirty(ViewState.DirtyLevel.FULL_RELOAD, null);
        }
    }

    private void execSound(ViewAction.Sound sound, RunState state) {
        Key key = sound.staticKey();
        if (key == null) {
            key = ViewFeedbackArgParsers.parseSoundKeyOrNull(evalPlain(sound.keyExpr(), state));
            if (key == null) return;
        }
        float vol = sound.volumeExpr().isStatic() ? sound.staticVolume()
                : ViewActionArgParsers.parseFloat(evalPlain(sound.volumeExpr(), state), 1.0F);
        float pitch = sound.pitchExpr().isStatic() ? sound.staticPitch()
                : ViewActionArgParsers.parseFloat(evalPlain(sound.pitchExpr(), state), 1.0F);
        bridge.playSound(viewState.viewer(), key, vol, pitch);
    }

    private void launchPrompt(ViewAction.Prompt prompt, RunState state, Runnable onSubmitted) {
        Component title = evalComp(prompt.title(), state);
        Component label = evalComp(prompt.label(), state);
        String initial = evalPlain(prompt.initial(), state);
        suspendAndShowDialog((viewer, expected) -> bridge.showPrompt(
                viewer, title, label, initial, prompt.maxLength(),
                input -> resumeDialogThen(expected, state, () -> {
                    viewState.setVar(prompt.varKey(), input, true);
                    onSubmitted.run();
                }),
                () -> cancelDialog(expected)
        ));
    }

    private void launchConfirm(ViewAction.Confirm confirm, RunState state, Runnable onConfirmed) {
        Component title = evalComp(confirm.title(), state);
        Component body = evalComp(confirm.body(), state);
        Component ok = evalComp(confirm.confirmLabel(), state);
        Component cancel = evalComp(confirm.cancelLabel(), state);
        suspendAndShowDialog((viewer, expected) -> bridge.showConfirm(
                viewer, title, body, ok, cancel,
                () -> resumeDialogThen(expected, state, onConfirmed),
                () -> cancelDialog(expected)
        ));
    }

    private void suspendAndShowDialog(BiConsumer<Player, Long> opener) {
        session.suspendForDialog();
        long expected = session.sessionEpoch();
        Player viewer = viewState.viewer();
        bridge.deferOnEntity(viewer, () -> {
            if (!session.isClosed() && session.sessionEpoch() == expected && bridge.isOnline(viewer)) {
                opener.accept(viewer, expected);
            }
        });
    }

    private void resumeDialogThen(long expectedEpoch, RunState state, Runnable action) {
        if (session.isClosed() || session.sessionEpoch() != expectedEpoch) return;
        state.resumedFromDialog = true;
        action.run();
    }

    private void cancelDialog(long expectedEpoch) {
        if (!session.isClosed() && session.sessionEpoch() == expectedEpoch) session.resumeFromDialog();
    }

    private void scheduleDelay(long ticks, Runnable continuation) {
        long expectedEpoch = session.sessionEpoch();
        Player viewer = viewState.viewer();
        bridge.runOnEntityDelayed(viewer, ticks, () -> {
            if (bridge.isOnline(viewer) && !session.isClosed() && session.sessionEpoch() == expectedEpoch) {
                continuation.run();
            }
        });
    }

    private void finishSegmentPartial(RunState state) {
        if (!state.viewChanged && !session.isSuspended()) session.flushDirty();
    }

    private void finishContinuation(RunState state) {
        if (!state.resumedFromDialog) {
            if (!state.viewChanged) session.flushDirty();
            return;
        }
        if (state.viewChanged) {
            if (!state.openedReplacementUi) bridge.closeDialog(viewState.viewer());
        } else if (!session.isClosed()) {
            session.resumeFromDialog();
        }
    }

    private ViewParams currentParams(RunState state) {
        return viewState.paramsFor(state.ctx.sourceId(), state.ctx.slot(), state.ctx.entry(), state.ctx.click());
    }

    private String evalPlain(CompiledRichText text, RunState state) {
        return text.renderPlain(viewState.services().placeholders(), viewState.viewer(), viewState.viewer(), currentParams(state));
    }

    private Component evalComp(CompiledRichText text, RunState state) {
        return text.render(viewState.services().placeholders(), viewState.viewer(), viewState.viewer(), currentParams(state));
    }
}

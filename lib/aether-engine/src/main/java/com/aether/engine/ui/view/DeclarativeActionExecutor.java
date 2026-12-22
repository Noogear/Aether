package com.aether.engine.ui.view;

import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.DeclarativeParams.SlotSnapshot;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Package-private continuation-based action executor driving all 21 atomic {@link MenuAction}
 * types and structured {@link MenuAction.Branch} blocks with coalesced refreshes, plugin-isolated
 * {@code open:}, command transition guards, and {@code WAIT_FOR_RESPONSE} dialog cleanup.
 */
final class DeclarativeActionExecutor {

    private static final class RunState {
        final @Nullable MenuClick click;
        final @Nullable String sourceId;
        final @Nullable SlotSnapshot slot;
        final @Nullable MenuItemEntry entry;
        final boolean inCloseEvent;
        boolean returned, viewChanged, openedReplacementUi, resumedFromDialog;

        RunState(
                @Nullable MenuClick click, @Nullable String sourceId, @Nullable SlotSnapshot slot,
                @Nullable MenuItemEntry entry, boolean inCloseEvent
        ) {
            this.click = click;
            this.sourceId = sourceId;
            this.slot = slot;
            this.entry = entry;
            this.inCloseEvent = inCloseEvent;
        }
    }

    private final DeclarativeViewHost session;
    private final DeclarativeBridge bridge;

    DeclarativeActionExecutor(DeclarativeViewHost session, DeclarativeBridge bridge) {
        this.session = session;
        this.bridge = bridge;
    }

    boolean executeClick(
            List<MenuAction> actions, @Nullable MenuClick click, @Nullable String sourceId,
            @Nullable SlotSnapshot slot, @Nullable MenuItemEntry entry
    ) {
        RunState state = new RunState(click, sourceId, slot, entry, false);
        runSegment(actions, 0, state, null);
        return state.viewChanged;
    }

    void executeLifecycle(List<MenuAction> actions, boolean inCloseEvent) {
        RunState state = new RunState(null, null, null, null, inCloseEvent);
        runSegment(actions, 0, state, null);
    }

    private void runSegment(List<MenuAction> actions, int startIndex, RunState state, @Nullable Runnable after) {
        for (int i = startIndex, n = actions.size(); i < n; i++) {
            if (state.returned) break;
            MenuAction act = actions.get(i);
            int nextIndex = i + 1;
            if (act instanceof MenuAction.Delay delay) {
                finishSegmentPartial(state);
                scheduleDelay(delay.ticks(), () -> runSegment(actions, nextIndex, state, after));
                return;
            }
            if (act instanceof MenuAction.Prompt prompt) {
                launchPrompt(prompt, state, () -> runSegment(actions, nextIndex, state, after));
                return;
            }
            if (act instanceof MenuAction.Confirm confirm) {
                launchConfirm(confirm, state, () -> runSegment(actions, nextIndex, state, after));
                return;
            }
            if (act instanceof MenuAction.Branch branch) {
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
            MenuAction.Branch branch, List<MenuAction> actions, int nextIndex, RunState state, @Nullable Runnable after
    ) {
        DeclarativeParams params = currentParams(state);
        List<MenuAction> chosen = branch.condition().test(session.conditionContext(params))
                ? branch.actions() : branch.deny();
        if (chosen.isEmpty()) return false;
        runSegment(chosen, 0, state, () -> runSegment(actions, nextIndex, state, after));
        return true;
    }

    private void executeSync(MenuAction act, RunState state) {
        if (execCommandOrView(act, state)) return;
        execStateOrFeedback(act, state);
    }

    private boolean execCommandOrView(MenuAction act, RunState state) {
        switch (act) {
            case MenuAction.PlayerCmd cmd -> execPlayerCommand(cmd, state);
            case MenuAction.ConsoleCmd cmd -> bridge.runConsoleCommand(sanitizeCmd(evalPlain(cmd.command(), state)));
            case MenuAction.OpenMenu open -> execOpen(open, state);
            case MenuAction.Page page -> execPage(page, state);
            case MenuAction.SwitchLayout sw -> session.switchLayout(evalPlain(sw.layoutId(), state).strip());
            case MenuAction.Filter filter -> execFilter(filter, state);
            case MenuAction.Refresh ref -> session.markDirty(
                    ref.isFull() ? DeclarativeState.DirtyLevel.FULL_RELOAD : DeclarativeState.DirtyLevel.SYMBOLS,
                    ref.symbols()
            );
            case MenuAction.Back back -> {
                state.viewChanged = true;
                state.openedReplacementUi = session.goBack(back.silent());
            }
            case MenuAction.Close close -> {
                state.viewChanged = true;
                session.closeTerminal(close.silent(), true);
            }
            default -> { return false; }
        }
        return true;
    }

    private void execStateOrFeedback(MenuAction act, RunState state) {
        switch (act) {
            case MenuAction.Arm arm -> { if (state.slot != null) session.armSlot(state.slot.raw(), arm.windowMillis()); }
            case MenuAction.SetVar set -> session.setVar(set.key(), evalPlain(set.value(), state), false);
            case MenuAction.ToggleVar tog -> session.toggleVar(tog.key());
            case MenuAction.IncVar inc -> session.incVar(inc.key(), inc.delta(), inc.integerStep(), inc.min(), inc.max());
            case MenuAction.Return ignored -> state.returned = true;
            case MenuAction.Message msg -> bridge.sendMessage(session.viewer(), evalComp(msg.text(), state));
            case MenuAction.ActionBar bar -> bridge.sendActionBar(session.viewer(), evalComp(bar.text(), state));
            case MenuAction.Title title -> bridge.showTitle(session.viewer(), evalComp(title.title(), state),
                    evalComp(title.subtitle(), state), title.fadeInTicks(), title.stayTicks(), title.fadeOutTicks());
            case MenuAction.Sound sound -> execSound(sound, state);
            default -> {}
        }
    }

    private void execPlayerCommand(MenuAction.PlayerCmd cmd, RunState state) {
        String resolved = sanitizeCmd(evalPlain(cmd.command(), state));
        if (resolved.isEmpty()) return;
        Player viewer = session.viewer();
        Runnable run = () -> {
            MenuNavHub hub = session.services().navHub();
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
        if (state.inCloseEvent) bridge.deferOnEntity(viewer, run);
        else run.run();
    }

    private void execOpen(MenuAction.OpenMenu open, RunState state) {
        MenuCatalog catalog = session.services().catalog();
        if (catalog == null) return;
        String target = evalPlain(open.targetId(), state).strip();
        String layout = open.layoutId() != null ? evalPlain(open.layoutId(), state).strip() : null;
        Map<String, String> resolvedArgs = new LinkedHashMap<>(open.args().size());
        for (var e : open.args().entrySet()) resolvedArgs.put(e.getKey(), evalPlain(e.getValue(), state));
        session.syncNavSnapshot();
        Player viewer = session.viewer();
        Runnable prevCloser = session.captureContainerCloser();
        MenuNavHub hub = session.services().navHub();
        var perm = session.services().permissionChecker();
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
                if (targetTpl != null && targetTpl.mode() == ViewTemplate.ViewMode.CHEST) {
                    bridge.closeDialog(viewer);
                }
            }
        }
    }

    private void execPage(MenuAction.Page page, RunState state) {
        String src = page.sourceId() != null ? page.sourceId() : state.sourceId;
        int exact = 1;
        if (page.op() == MenuAction.PageOp.EXACT && page.pageExpr() != null) {
            String raw = evalPlain(page.pageExpr(), state).strip();
            if (!MenuCondition.isStrictInteger(raw)) return;
            exact = Math.max(1, Integer.parseInt(raw));
        }
        session.navigatePage(src, page.op(), exact);
    }

    private void execFilter(MenuAction.Filter filter, RunState state) {
        String src = filter.sourceId() != null ? filter.sourceId() : state.sourceId;
        String key = filter.key() != null ? evalPlain(filter.key(), state) : null;
        String val = filter.value() != null ? evalPlain(filter.value(), state) : null;
        session.applyFilter(src, filter.op(), key, val);
    }

    private void execSound(MenuAction.Sound sound, RunState state) {
        Key key = sound.staticKey();
        if (key == null) {
            key = MenuActionArgParsers.parseSoundKeyOrNull(evalPlain(sound.keyExpr(), state));
            if (key == null) return;
        }
        float vol = sound.volumeExpr().isStatic() ? sound.staticVolume() : parseFloat(evalPlain(sound.volumeExpr(), state), 1.0F);
        float pitch = sound.pitchExpr().isStatic() ? sound.staticPitch() : parseFloat(evalPlain(sound.pitchExpr(), state), 1.0F);
        bridge.playSound(session.viewer(), key, vol, pitch);
    }

    private void launchPrompt(MenuAction.Prompt prompt, RunState state, Runnable onSubmitted) {
        Component title = evalComp(prompt.title(), state);
        Component label = evalComp(prompt.label(), state);
        String initial = evalPlain(prompt.initial(), state);
        session.suspendForDialog();
        long expected = session.sessionEpoch();
        bridge.deferOnEntity(session.viewer(), () -> {
            if (session.isClosed() || session.sessionEpoch() != expected || !bridge.isOnline(session.viewer())) return;
            bridge.showPrompt(
                    session.viewer(), title, label, initial, prompt.maxLength(),
                    input -> handlePromptSubmit(prompt.varKey(), input, expected, state, onSubmitted),
                    () -> handleDialogCancel(expected)
            );
        });
    }

    private void launchConfirm(MenuAction.Confirm confirm, RunState state, Runnable onConfirmed) {
        Component title = evalComp(confirm.title(), state);
        Component body = evalComp(confirm.body(), state);
        Component ok = evalComp(confirm.confirmLabel(), state);
        Component cancel = evalComp(confirm.cancelLabel(), state);
        session.suspendForDialog();
        long expected = session.sessionEpoch();
        bridge.deferOnEntity(session.viewer(), () -> {
            if (session.isClosed() || session.sessionEpoch() != expected || !bridge.isOnline(session.viewer())) return;
            bridge.showConfirm(
                    session.viewer(), title, body, ok, cancel,
                    () -> handleConfirmOk(expected, state, onConfirmed),
                    () -> handleDialogCancel(expected)
            );
        });
    }

    private void handlePromptSubmit(
            String varKey, String input, long expectedEpoch, RunState state, Runnable onSubmitted
    ) {
        if (session.isClosed() || session.sessionEpoch() != expectedEpoch) return;
        session.setVar(varKey, input, true);
        state.resumedFromDialog = true;
        onSubmitted.run();
    }

    private void handleConfirmOk(long expectedEpoch, RunState state, Runnable onConfirmed) {
        if (session.isClosed() || session.sessionEpoch() != expectedEpoch) return;
        state.resumedFromDialog = true;
        onConfirmed.run();
    }

    private void handleDialogCancel(long expectedEpoch) {
        if (!session.isClosed() && session.sessionEpoch() == expectedEpoch) {
            session.resumeFromDialog();
        }
    }

    private void scheduleDelay(long ticks, Runnable continuation) {
        long expectedEpoch = session.sessionEpoch();
        bridge.runOnEntityDelayed(session.viewer(), ticks, () -> {
            if (!bridge.isOnline(session.viewer()) || session.isClosed() || session.sessionEpoch() != expectedEpoch) return;
            continuation.run();
        });
    }

    private void finishSegmentPartial(RunState state) {
        if (!state.viewChanged && !session.isSuspended()) session.flushDirty();
    }

    private void finishContinuation(RunState state) {
        if (state.resumedFromDialog) {
            if (state.viewChanged) {
                if (!state.openedReplacementUi) bridge.closeDialog(session.viewer());
            } else if (!session.isClosed()) {
                session.resumeFromDialog();
            }
            return;
        }
        if (!state.viewChanged) session.flushDirty();
    }

    private DeclarativeParams currentParams(RunState state) {
        return session.paramsFor(state.sourceId, state.slot, state.entry, state.click);
    }

    private String evalPlain(CompiledRichText text, RunState state) {
        return text.renderPlain(session.services().placeholders(), session.viewer(), session.viewer(), currentParams(state));
    }

    private Component evalComp(CompiledRichText text, RunState state) {
        return text.render(session.services().placeholders(), session.viewer(), session.viewer(), currentParams(state));
    }

    private static String sanitizeCmd(String raw) {
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').strip();
        return cleaned.startsWith("/") ? cleaned.substring(1).strip() : cleaned;
    }

    private static float parseFloat(String raw, float fallback) {
        Double parsed = MenuCondition.parseFiniteDouble(raw.strip());
        return parsed != null ? parsed.floatValue() : fallback;
    }
}

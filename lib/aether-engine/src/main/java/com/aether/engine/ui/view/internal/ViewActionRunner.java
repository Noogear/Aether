package com.aether.engine.ui.view.internal;

import com.aether.core.execution.ActionArgParsers;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionOutcome;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ActionRuntime;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.registry.AssetKey;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Engine-internal {@link ActionRuntime} executing compiled {@link ActionProgram}s (including
 * {@code when}/{@code switch} and internal {@link UiAction} nodes) against any {@link ViewHost}.
 */
public final class ViewActionRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(ViewActionRunner.class);

    private record ExecCtx(
            @Nullable MenuClick click, @Nullable String sourceId,
            @Nullable SlotSnapshot slot, @Nullable Entry entry, boolean inCloseEvent
    ) {}

    private final ViewHost session;
    private final ViewState viewState;
    private final ViewSourceStore sources;
    private final ViewBridge bridge;

    public ViewActionRunner(ViewHost session, ViewBridge bridge) {
        this.session = session;
        this.viewState = session.state();
        this.sources = session.sources();
        this.bridge = bridge;
    }

    public boolean executeClick(
            ActionProgram program, @Nullable MenuClick click, @Nullable String sourceId,
            @Nullable SlotSnapshot slot, @Nullable Entry entry
    ) {
        RunAdapter adapter = new RunAdapter(new ExecCtx(click, sourceId, slot, entry, false));
        ExecutionContext ctx = viewState.executionContext(sourceId, slot, entry, click);
        program.execute(ctx, adapter);
        return adapter.viewChanged;
    }

    public void executeLifecycle(ActionProgram program, boolean inCloseEvent) {
        RunAdapter adapter = new RunAdapter(new ExecCtx(null, null, null, null, inCloseEvent));
        ExecutionContext ctx = viewState.executionContext(null, null, null, null);
        program.execute(ctx, adapter);
    }

    private final class RunAdapter implements ActionRuntime {
        final ExecCtx meta;
        boolean viewChanged;
        boolean openedReplacementUi;
        boolean resumedFromDialog;

        RunAdapter(ExecCtx meta) {
            this.meta = meta;
        }

        @Override
        public void runPlayerCommand(ExecutionContext ctx, CompiledText command) {
            String resolved = ActionArgParsers.sanitizeCmd(evalPlain(command, ctx));
            if (resolved.isEmpty()) {
                return;
            }
            Player viewer = viewState.viewer();
            Runnable run = () -> {
                ViewNavHub hub = viewState.services().navHub();
                long sessionEpoch = session.sessionEpoch();
                long beforeNavEpoch = hub != null ? hub.epoch(viewer.getUniqueId()) : 0L;
                if (hub != null) {
                    hub.runInTransition(viewer.getUniqueId(), () -> bridge.runPlayerCommand(viewer, resolved));
                } else {
                    bridge.runPlayerCommand(viewer, resolved);
                }
                boolean openedNew = (hub != null && hub.epoch(viewer.getUniqueId()) != beforeNavEpoch)
                        || session.isLiveContainerReplaced();
                if (openedNew) {
                    viewChanged = true;
                    openedReplacementUi = true;
                    if (session.sessionEpoch() == sessionEpoch) session.detachForTransition(true);
                }
            };
            if (meta.inCloseEvent) {
                bridge.deferOnEntity(viewer, run);
            } else {
                run.run();
            }
        }

        @Override
        public void runConsoleCommand(ExecutionContext ctx, CompiledText command) {
            bridge.runConsoleCommand(ActionArgParsers.sanitizeCmd(evalPlain(command, ctx)));
        }

        @Override
        public void sendMessage(ExecutionContext ctx, CompiledText text) {
            bridge.sendMessage(viewState.viewer(), evalComp(text, ctx));
        }

        @Override
        public void sendActionBar(ExecutionContext ctx, CompiledText text) {
            bridge.sendActionBar(viewState.viewer(), evalComp(text, ctx));
        }

        @Override
        public void showTitle(ExecutionContext ctx, ActionNode.Title title) {
            bridge.showTitle(
                    viewState.viewer(),
                    evalComp(title.title(), ctx),
                    evalComp(title.subtitle(), ctx),
                    title.fadeInTicks(), title.stayTicks(), title.fadeOutTicks()
            );
        }

        @Override
        public void playSound(ExecutionContext ctx, ActionNode.Sound sound) {
            AssetKey assetKey = sound.staticKey();
            if (assetKey == null) {
                String rawKey = evalPlain(sound.keyExpr(), ctx);
                assetKey = ActionArgParsers.parseSoundKeyOrNull(rawKey);
                if (assetKey == null) {
                    LOGGER.warn("Invalid sound key '{}' in view '{}'", rawKey, viewState.menuId());
                    return;
                }
            }
            float vol = sound.volumeExpr().isStatic() ? sound.staticVolume() : parseSoundFloat(sound.volumeExpr(), ctx, "volume");
            float pitch = sound.pitchExpr().isStatic() ? sound.staticPitch() : parseSoundFloat(sound.pitchExpr(), ctx, "pitch");
            bridge.playSound(viewState.viewer(), Key.key(assetKey.namespace(), assetKey.path()), vol, pitch);
        }

        private float parseSoundFloat(CompiledText expr, ExecutionContext ctx, String label) {
            String raw = evalPlain(expr, ctx);
            Float parsed = ActionArgParsers.tryParseFloat(raw);
            if (parsed != null) return parsed;
            LOGGER.warn("Invalid sound {} '{}' in view '{}'; defaulting to 1.0", label, raw, viewState.menuId());
            return 1.0F;
        }

        @Override
        public void setVar(ExecutionContext ctx, ActionNode.SetVar set) {
            String value = set.mathExpr() != null ? set.mathExpr().formatValue(ctx) : evalPlain(set.value(), ctx);
            viewState.setVar(set.key(), value, false);
            ctx.setVar(set.key(), value);
        }

        @Override
        public void toggleVar(ExecutionContext ctx, ActionNode.ToggleVar tog) {
            ctx.setVar(tog.key(), viewState.toggleVar(tog.key()));
        }

        @Override
        public void incVar(ExecutionContext ctx, ActionNode.IncVar inc) {
            ctx.setVar(inc.key(), viewState.incVar(inc.key(), inc.delta(), inc.integerStep(), inc.min(), inc.max()));
        }

        @Override
        public void scheduleDelay(ExecutionContext ctx, long ticks, Runnable continuation) {
            long expectedEpoch = session.sessionEpoch();
            Player viewer = viewState.viewer();
            bridge.runOnEntityDelayed(viewer, ticks, () -> {
                if (bridge.isOnline(viewer) && !session.isClosed() && session.sessionEpoch() == expectedEpoch) {
                    continuation.run();
                }
            });
        }

        @Override
        public ActionOutcome executeUiAction(
                ExecutionContext ctx, ActionNode.UiAction action, Runnable continuation
        ) {
            if (!(action instanceof UiAction ui)) {
                throw new IllegalStateException("Unsupported UiAction node: " + action.getClass().getName());
            }
            return switch (ui) {
                case UiAction.Prompt prompt -> {
                    launchPrompt(prompt, ctx, continuation);
                    yield ActionOutcome.SUSPENDED;
                }
                case UiAction.Confirm confirm -> {
                    launchConfirm(confirm, ctx, continuation);
                    yield ActionOutcome.SUSPENDED;
                }
                default -> {
                    executeSyncUi(ui, ctx);
                    yield ActionOutcome.COMPLETED;
                }
            };
        }

        @Override
        public void onBeforeSuspend(ExecutionContext ctx) {
            if (!viewChanged && !session.isSuspended()) {
                session.flushDirty();
            }
        }

        @Override
        public void onComplete(ExecutionContext ctx, ActionOutcome outcome) {
            if (!resumedFromDialog) {
                if (!viewChanged) {
                    session.flushDirty();
                }
                return;
            }
            if (viewChanged) {
                if (!openedReplacementUi) {
                    bridge.closeDialog(viewState.viewer());
                }
            } else if (!session.isClosed()) {
                session.resumeFromDialog();
            }
        }

        private void executeSyncUi(UiAction ui, ExecutionContext ctx) {
            switch (ui) {
                case UiAction.OpenView open -> execOpen(open, ctx);
                case UiAction.SwitchLayout sw -> {
                    if (viewState.switchLayout(evalPlain(sw.layoutId(), ctx).strip())) {
                        session.onLayoutSwitched();
                    }
                }
                case UiAction.Back back -> {
                    viewChanged = true;
                    openedReplacementUi = session.goBack(back.silent());
                }
                case UiAction.Close close -> {
                    viewChanged = true;
                    session.closeTerminal(close.silent(), true);
                }
                case UiAction.Page page -> execPage(page, ctx);
                case UiAction.Scroll scroll -> execScroll(scroll, ctx);
                case UiAction.Filter filter -> execFilter(filter, ctx);
                case UiAction.Refresh ref -> viewState.markDirty(
                        ref.isFull() ? ViewState.DirtyLevel.FULL_RELOAD : ViewState.DirtyLevel.SYMBOLS, ref.symbols()
                );
                case UiAction.Arm arm -> {
                    if (meta.slot != null) {
                        session.armSlot(meta.slot.raw(), arm.windowMillis());
                    }
                }
                case UiAction.Prompt _, UiAction.Confirm _ -> throw new AssertionError("Handled in executeUiAction");
            }
        }

        private void execOpen(UiAction.OpenView open, ExecutionContext ctx) {
            ViewCatalog catalog = viewState.services().catalog();
            if (catalog == null) {
                LOGGER.warn("View '{}' executed 'open:' without a bound ViewCatalog", viewState.menuId());
                return;
            }
            String target = evalPlain(open.targetId(), ctx).strip();
            String layout = open.layoutId() != null ? evalPlain(open.layoutId(), ctx).strip() : null;
            Map<String, String> resolvedArgs = new LinkedHashMap<>(open.args().size());
            for (var e : open.args().entrySet()) {
                resolvedArgs.put(e.getKey(), evalPlain(e.getValue(), ctx));
            }
            session.syncNavSnapshot();
            Player viewer = viewState.viewer();
            Runnable prevCloser = session.captureContainerCloser();
            ViewNavHub hub = viewState.services().navHub();
            var perm = viewState.services().permissionChecker();
            long sessionEpoch = session.sessionEpoch();
            boolean[] opened = new boolean[1];
            Runnable openCall = () -> opened[0] = catalog.open(viewer, target, layout, resolvedArgs, TextParams.EMPTY, perm);
            if (hub != null) {
                hub.runInTransition(viewer.getUniqueId(), openCall);
            } else {
                openCall.run();
            }
            if (opened[0]) {
                viewChanged = true;
                openedReplacementUi = true;
                // 同步回调可能已经重开当前表单，旧点击不得再关闭新帧。
                if (session.sessionEpoch() != sessionEpoch) return;
                session.detachForTransition(open.silent());
                if (prevCloser != null) {
                    prevCloser.run();
                }
                if (session.isDialogView()) {
                    ViewTemplate targetTpl = catalog.viewTemplate(target, viewer);
                    if (targetTpl != null && !targetTpl.isDialogOverlay()) {
                        bridge.closeDialog(viewer);
                    }
                }
            }
        }

        private void execPage(UiAction.Page page, ExecutionContext ctx) {
            String src = viewState.resolveSourceId(page.sourceId() != null ? page.sourceId() : meta.sourceId);
            if (src == null) return;
            int exact = 1;
            if (page.op() == UiAction.PageOp.EXACT && page.pageExpr() != null) {
                String rawPage = evalPlain(page.pageExpr(), ctx).strip();
                Integer parsed = ConditionExpr.parseStrictInt(rawPage);
                if (parsed == null || parsed < 1) {
                    LOGGER.warn("Invalid page expression '{}' in view '{}'", rawPage, viewState.menuId());
                    return;
                }
                exact = parsed;
            }
            markSourceMutated(sources.navigatePage(src, page.op(), exact));
        }

        private void execScroll(UiAction.Scroll scroll, ExecutionContext ctx) {
            String src = viewState.resolveSourceId(scroll.sourceId() != null ? scroll.sourceId() : meta.sourceId);
            if (src == null) return;
            int step = 0;
            if (scroll.stepExpr() != null) {
                String rawStep = evalPlain(scroll.stepExpr(), ctx).strip();
                Integer parsed = ConditionExpr.parseStrictInt(rawStep);
                if (parsed == null || (scroll.op() == UiAction.ScrollOp.EXACT ? parsed < 0 : parsed < 1)) {
                    LOGGER.warn("Invalid scroll expression '{}' for op {} in view '{}'", rawStep, scroll.op(), viewState.menuId());
                    return;
                }
                step = parsed;
            }
            markSourceMutated(sources.scroll(src, scroll.op(), step));
        }

        private void execFilter(UiAction.Filter filter, ExecutionContext ctx) {
            String src = viewState.resolveSourceId(filter.sourceId() != null ? filter.sourceId() : meta.sourceId);
            if (src == null) return;
            String key = filter.key() != null ? evalPlain(filter.key(), ctx) : null;
            String val = filter.value() != null ? evalPlain(filter.value(), ctx) : null;
            markSourceMutated(sources.applyFilter(src, filter.op(), key, val));
        }

        private void markSourceMutated(boolean changed) {
            if (changed) {
                viewState.disarmQuietly();
                viewState.markDirty(ViewState.DirtyLevel.FULL_RELOAD, null);
            }
        }

        private void launchPrompt(UiAction.Prompt prompt, ExecutionContext ctx, Runnable continuation) {
            Component title = evalComp(prompt.title(), ctx);
            Component label = evalComp(prompt.label(), ctx);
            String initial = evalPlain(prompt.initial(), ctx);
            suspendAndShowDialog((viewer, expected) -> bridge.showPrompt(
                    viewer, title, label, initial, prompt.maxLength(),
                    input -> resumeDialogThen(expected, () -> {
                        viewState.setVar(prompt.varKey(), input, true);
                        ctx.setVar(prompt.varKey(), input);
                        continuation.run();
                    }),
                    () -> cancelDialog(expected)
            ));
        }

        private void launchConfirm(UiAction.Confirm confirm, ExecutionContext ctx, Runnable continuation) {
            Component title = evalComp(confirm.title(), ctx);
            Component body = evalComp(confirm.body(), ctx);
            Component ok = evalComp(confirm.confirmLabel(), ctx);
            Component cancel = evalComp(confirm.cancelLabel(), ctx);
            suspendAndShowDialog((viewer, expected) -> bridge.showConfirm(
                    viewer, title, body, ok, cancel,
                    () -> resumeDialogThen(expected, continuation),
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

        private void resumeDialogThen(long expectedEpoch, Runnable action) {
            if (session.isClosed() || session.sessionEpoch() != expectedEpoch) {
                return;
            }
            resumedFromDialog = true;
            action.run();
        }

        private void cancelDialog(long expectedEpoch) {
            if (!session.isClosed() && session.sessionEpoch() == expectedEpoch) {
                session.resumeFromDialog();
            }
        }

        private String evalPlain(CompiledText text, ExecutionContext ctx) {
            return ctx.eval(text);
        }

        private Component evalComp(CompiledText text, ExecutionContext ctx) {
            TextParams params = ViewExecutionContext.asTextParams(ctx);
            return text.cachedAttachment(CompiledRichText::compile)
                    .render(viewState.services().placeholders(), viewState.viewer(), viewState.viewer(), params);
        }
    }
}

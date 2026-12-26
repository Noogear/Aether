package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.internal.ViewExecutionContext;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;

import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.dialog.DialogFrame.BodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.BooleanInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ButtonEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.InputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ItemBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.NativeClick;
import com.aether.engine.ui.view.dialog.DialogFrame.NumberRangeInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.OptionEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.SingleOptionInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextInputEntry;
import com.aether.engine.ui.view.dialog.DialogElements.BodyBranch;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRule;
import com.aether.engine.ui.view.dialog.DialogElements.BooleanInputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonBranch;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonRule;
import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.InputBranch;
import com.aether.engine.ui.view.dialog.DialogElements.InputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.InputRule;
import com.aether.engine.ui.view.dialog.DialogElements.ItemBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.NativeAction;
import com.aether.engine.ui.view.dialog.DialogElements.NumberRangeInputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.OptionSpec;
import com.aether.engine.ui.view.dialog.DialogElements.PlainMessageDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.RefKind;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import com.aether.engine.ui.view.dialog.DialogElements.SingleOptionInputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.TextInputDisplay;
import com.aether.engine.ui.view.dialog.DialogTemplate.AfterAction;
import com.aether.engine.ui.view.dialog.DialogTemplate.Kind;
import com.aether.engine.ui.view.dialog.DialogTemplate.Page;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Package-private renderer evaluating conditions, incremental-override branches, data sources,
 * and preserved form drafts into an immutable {@link DialogFrame}.
 */
final class DialogRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(DialogRenderer.class);

    @FunctionalInterface
    interface ClickDispatcher {
        void onButtonClick(
                long frameEpoch, String buttonId, boolean isCancelSlot, @Nullable String sourceId,
                @Nullable SlotSnapshot slot, @Nullable Entry entry,
                ActionProgram actions, Map<String, String> submittedInputs
        );
    }

    private final DialogView.Config config;
    private final Player viewer;
    private final ViewBridge bridge;
    private final ViewSourceStore sources;

    DialogRenderer(
            DialogView.Config config, Player viewer,
            ViewBridge bridge, ViewSourceStore sources
    ) {
        this.config = config;
        this.viewer = viewer;
        this.bridge = bridge;
        this.sources = sources;
    }

    DialogFrame render(
            String layoutId, Page page, long frameEpoch, Map<String, String> draft,
            DialogSession host, ClickDispatcher dispatcher
    ) {
        TextParams rootParams = host.paramsFor(null, null, null);
        Component title = evalComp(config.template().titleFor(layoutId), rootParams);
        CompiledRichText extRaw = config.template().externalTitleFor(layoutId);
        Component extTitle = extRaw != null ? evalComp(extRaw, rootParams) : null;
        List<BodyEntry> bodies = renderBodies(page.bodies(), host);
        List<InputEntry> inputs = renderInputs(page.inputs(), draft, host);
        boolean[] flags = new boolean[2]; // [0] = hasCallback, [1] = hasNative
        List<ButtonEntry> buttons = renderButtons(page.buttons(), frameEpoch, host, dispatcher, flags);
        ButtonEntry yes = renderSingleButton(page.yes(), false, frameEpoch, host, dispatcher, flags);
        ButtonEntry no = renderSingleButton(page.no(), true, frameEpoch, host, dispatcher, flags);
        ButtonEntry noticeAct = renderSingleButton(page.action(), false, frameEpoch, host, dispatcher, flags);
        ButtonEntry exit = renderSingleButton(page.exitAction(), true, frameEpoch, host, dispatcher, flags);
        AfterAction effectiveAfter = resolveAfterAction(page, flags[0], flags[1]);
        Map<String, DialogFrame> inlineDialogs = renderInlineDialogs(page, frameEpoch, host, dispatcher);
        return new DialogFrame(
                page.resolvedKind(), title, extTitle, page.canCloseWithEscape(), page.pause(),
                effectiveAfter, page.columns(), page.buttonWidth(),
                Duration.ofSeconds(config.template().options().lifetimeSeconds()),
                new AtomicBoolean(false), bodies, inputs, buttons, yes, no, noticeAct, exit,
                page.dialogs(), inlineDialogs
        );
    }

    private Map<String, DialogFrame> renderInlineDialogs(
            Page page, long frameEpoch, DialogSession host, ClickDispatcher dispatcher
    ) {
        ViewCatalog catalog = config.services().catalog();
        if (page.resolvedKind() != Kind.DIALOG_LIST || catalog == null || page.dialogs().isEmpty()) return Map.of();
        Map<String, DialogFrame> out = new LinkedHashMap<>();
        for (DialogRef ref : page.dialogs()) {
            if (ref.kind() != RefKind.DIALOG || out.containsKey(ref.id())) continue;
            DialogTemplate child = catalog.templateAs(ref.id(), viewer, DialogTemplate.class);
            if (child == null) {
                LOGGER.warn("Dialog '{}' references missing inline dialog '{}'", config.menuId(), ref.id());
                continue;
            }
            if (!child.isPermitted(viewer, config.services().permissionChecker())) continue;
            Page childPage = child.defaultPage();
            if (childPage.resolvedKind() == Kind.DIALOG_LIST) {
                LOGGER.warn("Dialog '{}' skipped nested dialog_list '{}'", config.menuId(), ref.id());
                continue;
            }
            var childCfg = new DialogView.Config(
                    child, catalog.qualify(ref.id()), child.defaultLayoutId(),
                    config.args(), Map.of(), Map.of(), config.services(), config.dialogSupported()
            );
            var childRenderer = new DialogRenderer(childCfg, viewer, bridge, sources);
            out.put(ref.id(), childRenderer.render(child.defaultLayoutId(), childPage, frameEpoch, Map.of(), host, dispatcher));
        }
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }

    private AfterAction resolveAfterAction(Page page, boolean hasCallback, boolean hasNative) {
        if (!config.template().options().seamless()) return page.afterAction();
        if (!hasCallback) return AfterAction.CLOSE;
        if (!hasNative) return AfterAction.WAIT_FOR_RESPONSE;
        return page.pause() ? AfterAction.WAIT_FOR_RESPONSE : AfterAction.NONE;
    }

    private List<BodyEntry> renderBodies(List<BodyRule> rules, DialogSession host) {
        List<BodyEntry> out = new ArrayList<>();
        for (BodyRule rule : rules) {
            String sourceId = rule.sourceId();
            if (sourceId == null) {
                ExecutionContext evalCtx = host.executionContext(null, null, null);
                TextParams params = ViewExecutionContext.asTextParams(evalCtx);
                BodyBranch matched = matchFirst(rule.branches(), BodyBranch::condition, evalCtx);
                if (matched != null) addBody(out, matched.display(), null, params);
                continue;
            }
            List<Entry> entries = sources.entriesOf(sourceId);
            if (entries.isEmpty()) {
                SlotSnapshot emptySnap = new SlotSnapshot(0, 1, ' ', 1, 0, 0, false, false);
                ExecutionContext evalCtx = host.executionContext(sourceId, emptySnap, null);
                TextParams params = ViewExecutionContext.asTextParams(evalCtx);
                BodyBranch matched = matchFirst(rule.branches(), BodyBranch::condition, evalCtx);
                if (matched != null) addBody(out, matched.display(), null, params);
                continue;
            }
            int offset = sources.windowOffset(sourceId);
            for (int i = 0, n = entries.size(); i < n; i++) {
                Entry entry = entries.get(i);
                SlotSnapshot snap = new SlotSnapshot(i, 1, ' ', n, i, offset + i, true, false);
                ExecutionContext evalCtx = host.executionContext(sourceId, snap, entry);
                TextParams params = ViewExecutionContext.asTextParams(evalCtx);
                BodyBranch matched = matchFirst(rule.branches(), BodyBranch::condition, evalCtx);
                if (matched != null) addBody(out, matched.display(), entry, params);
            }
        }
        return out;
    }

    private void addBody(List<BodyEntry> out, BodyDisplay disp, @Nullable Entry entry, TextParams params) {
        if (disp instanceof PlainMessageDisplay pm) {
            Component text = evalLinesJoined(pm.contents(), params);
            out.add(new TextBodyEntry(text, pm.width()));
        } else if (disp instanceof ItemBodyDisplay ib) {
            ItemStack item = bridge.renderItem(ib.item(), entry, config.services().items(),
                    config.services().placeholders(), viewer, params);
            if (item == null || item.isEmpty()) {
                LOGGER.warn("Dialog '{}' skipped empty item body for viewer {}", config.menuId(), viewer.getUniqueId());
                return;
            }
            TextBodyEntry desc = ib.description() != null
                    ? new TextBodyEntry(evalLinesJoined(ib.description().contents(), params), ib.description().width()) : null;
            out.add(new ItemBodyEntry(item, desc, ib.showDecorations(), ib.showTooltip(), ib.width(), ib.height()));
        }
    }

    private List<InputEntry> renderInputs(List<InputRule> rules, Map<String, String> draft, DialogSession host) {
        List<InputEntry> out = new ArrayList<>();
        for (InputRule rule : rules) {
            ExecutionContext evalCtx = host.executionContext(rule.sourceId(), null, null);
            TextParams params = ViewExecutionContext.asTextParams(evalCtx);
            InputBranch matched = matchFirst(rule.branches(), InputBranch::condition, evalCtx);
            if (matched == null) continue;
            String initial = draft.get(rule.key());
            if (initial == null && matched.display() instanceof SingleOptionInputDisplay) {
                initial = params.string("var.initial." + rule.key());
            }
            InputEntry built = buildInputEntry(rule, matched.display(), initial, params);
            if (built != null) out.add(built);
        }
        return out;
    }

    private @Nullable InputEntry buildInputEntry(
            InputRule rule, InputDisplay disp, @Nullable String draftVal, TextParams params
    ) {
        return switch (disp) {
            case TextInputDisplay t -> {
                String init = draftVal != null ? draftVal : evalPlain(t.initial(), params);
                if (init.length() > t.maxLength()) init = init.substring(0, t.maxLength());
                yield new TextInputEntry(rule.key(), evalComp(t.label(), params), t.width(),
                        t.labelVisible(), init, t.maxLength(), t.multiline());
            }
            case BooleanInputDisplay b -> {
                boolean init = draftVal != null
                        ? (b.onTrue().equalsIgnoreCase(draftVal) || "true".equalsIgnoreCase(draftVal))
                        : "true".equalsIgnoreCase(evalPlain(b.initial(), params).strip());
                yield new BooleanInputEntry(rule.key(), evalComp(b.label(), params), init, b.onTrue(), b.onFalse());
            }
            case NumberRangeInputDisplay nr -> buildNumberRange(rule.key(), nr, draftVal, params);
            case SingleOptionInputDisplay so -> buildSingleOption(rule, so, draftVal, params);
        };
    }

    private @Nullable InputEntry buildNumberRange(
            String key, NumberRangeInputDisplay nr, @Nullable String draftVal, TextParams params
    ) {
        String rawStart = evalPlain(nr.start(), params).strip();
        String rawEnd = evalPlain(nr.end(), params).strip();
        Double s = ConditionExpr.parseFiniteDouble(rawStart);
        Double e = ConditionExpr.parseFiniteDouble(rawEnd);
        if (s == null || e == null || s >= e) {
            LOGGER.warn("Dialog '{}' skipped number_range '{}': invalid bounds [{}, {}]", config.menuId(), key, rawStart, rawEnd);
            return null;
        }
        float start = s.floatValue(), end = e.floatValue();
        Float init = parseSliderInitial(key, nr, draftVal, params, start, end);
        Float step = parseSliderStep(key, nr, params);
        return new NumberRangeInputEntry(key, evalComp(nr.label(), params), start, end, nr.width(), nr.labelFormat(), init, step);
    }

    private @Nullable Float parseSliderInitial(
            String key, NumberRangeInputDisplay nr, @Nullable String draftVal, TextParams params, float start, float end
    ) {
        String rawInit = draftVal != null ? draftVal : (nr.initial() != null ? evalPlain(nr.initial(), params).strip() : null);
        if (rawInit == null || rawInit.isEmpty()) return null;
        Double parsed = ConditionExpr.parseFiniteDouble(rawInit);
        if (parsed == null) {
            LOGGER.warn("Dialog '{}' ignored invalid number_range '{}' initial '{}'", config.menuId(), key, rawInit);
            return null;
        }
        float value = parsed.floatValue();
        if (value < start || value > end) {
            LOGGER.warn("Dialog '{}' clamped number_range '{}' initial {} into [{}, {}]", config.menuId(), key, value, start, end);
            return Math.max(start, Math.min(end, value));
        }
        return value;
    }

    private @Nullable Float parseSliderStep(String key, NumberRangeInputDisplay nr, TextParams params) {
        if (nr.step() == null) return null;
        String rawStep = evalPlain(nr.step(), params).strip();
        Double parsed = ConditionExpr.parseFiniteDouble(rawStep);
        if (parsed != null && parsed > 0.0D) return parsed.floatValue();
        LOGGER.warn("Dialog '{}' ignored invalid number_range '{}' step '{}'", config.menuId(), key, rawStep);
        return null;
    }

    private @Nullable InputEntry buildSingleOption(
            InputRule rule, SingleOptionInputDisplay so, @Nullable String draftVal, TextParams params
    ) {
        List<OptionEntry> built = new ArrayList<>();
        String sourceId = rule.sourceId();
        if (sourceId != null) {
            for (Entry entry : sources.entriesOf(sourceId)) {
                String optId = entry.params().string("id");
                if (optId == null || optId.isBlank()) continue;
                Component label = entry.params().component("label");
                if (label == null && entry.prototype() != null) label = entry.prototype().effectiveName();
                built.add(new OptionEntry(optId, label != null ? label : Component.text(optId), optId.equals(draftVal)));
            }
        }
        for (OptionSpec spec : so.options()) {
            Component disp = spec.display() != null ? evalComp(spec.display(), params) : null;
            boolean sel = draftVal != null ? spec.id().equals(draftVal) : spec.initial();
            built.add(new OptionEntry(spec.id(), disp, sel));
        }
        return built.isEmpty() ? null
                : new SingleOptionInputEntry(rule.key(), evalComp(so.label(), params), List.copyOf(built), so.width(), so.labelVisible());
    }

    private List<ButtonEntry> renderButtons(
            List<ButtonRule> rules, long frameEpoch, DialogSession host,
            ClickDispatcher dispatcher, boolean[] flags
    ) {
        List<ButtonEntry> out = new ArrayList<>();
        for (ButtonRule rule : rules) {
            String sourceId = rule.sourceId();
            if (sourceId == null) {
                ButtonEntry entry = renderSingleButton(rule, false, frameEpoch, host, dispatcher, flags);
                if (entry != null) out.add(entry);
                continue;
            }
            List<Entry> items = sources.entriesOf(sourceId);
            if (items.isEmpty()) {
                SlotSnapshot snap = new SlotSnapshot(0, 1, ' ', 1, 0, 0, false, false);
                ButtonEntry emptyBtn = materializeButton(rule, false, snap, null, frameEpoch, host, dispatcher, flags);
                if (emptyBtn != null) out.add(emptyBtn);
                continue;
            }
            int offset = sources.windowOffset(sourceId);
            for (int i = 0, n = items.size(); i < n; i++) {
                SlotSnapshot snap = new SlotSnapshot(i, 1, ' ', n, i, offset + i, true, false);
                ButtonEntry btn = materializeButton(rule, false, snap, items.get(i), frameEpoch, host, dispatcher, flags);
                if (btn != null) out.add(btn);
            }
        }
        return out;
    }

    private @Nullable ButtonEntry renderSingleButton(
            @Nullable ButtonRule rule, boolean isCancelSlot, long frameEpoch,
            DialogSession host, ClickDispatcher dispatcher, boolean[] flags
    ) {
        return rule == null ? null : materializeButton(rule, isCancelSlot, null, null, frameEpoch, host, dispatcher, flags);
    }

    private @Nullable ButtonEntry materializeButton(
            ButtonRule rule, boolean isCancelSlot, @Nullable SlotSnapshot snap, @Nullable Entry entry,
            long frameEpoch, DialogSession host, ClickDispatcher dispatcher, boolean[] flags
    ) {
        ExecutionContext evalCtx = host.executionContext(rule.sourceId(), snap, entry);
        TextParams params = ViewExecutionContext.asTextParams(evalCtx);
        ButtonBranch matched = matchFirst(rule.branches(), ButtonBranch::condition, evalCtx);
        if (matched == null) return null;
        Component label = evalComp(matched.display().label(), params);
        Component tooltip = matched.display().tooltip().isEmpty() ? null : evalLinesJoined(matched.display().tooltip(), params);
        ButtonAction effectiveAct = resolveButtonAction(rule, matched, entry != null);
        if (effectiveAct instanceof NativeAction na) {
            flags[1] = true;
            return new ButtonEntry(rule.id(), label, tooltip, matched.display().width(),
                    new NativeClick(na.kind(), evalPlain(na.value(), params)), null);
        }
        ActionProgram actions = effectiveAct instanceof ServerActions sa ? sa.program() : ActionProgram.EMPTY;
        if (actions.isEmpty() && !(isCancelSlot && config.template().options().backOnEsc())) {
            return new ButtonEntry(rule.id(), label, tooltip, matched.display().width(), null, null);
        }
        flags[0] = true;
        return new ButtonEntry(rule.id(), label, tooltip, matched.display().width(), null,
                (p, submitted) -> dispatcher.onButtonClick(frameEpoch, rule.id(), isCancelSlot, rule.sourceId(), snap, entry, actions, submitted));
    }

    private static ButtonAction resolveButtonAction(ButtonRule rule, ButtonBranch matched, boolean hasItem) {
        if (matched.explicitActions()) return matched.action();
        if (!matched.action().isEmpty()) return matched.action();
        return (rule.isDataSource() && !hasItem) ? ServerActions.EMPTY : rule.fallbackAction();
    }

    private static <T> @Nullable T matchFirst(
            List<T> branches, Function<T, ConditionExpr> condOf, ExecutionContext ctx
    ) {
        for (int i = 0, n = branches.size(); i < n; i++) {
            T branch = branches.get(i);
            if (condOf.apply(branch).test(ctx)) return branch;
        }
        return null;
    }

    private String evalPlain(CompiledRichText text, TextParams params) {
        return text.renderPlain(config.services().placeholders(), viewer, viewer, params);
    }

    private Component evalComp(CompiledRichText text, TextParams params) {
        return text.render(config.services().placeholders(), viewer, viewer, params);
    }

    private Component evalLinesJoined(List<CompiledRichText> lines, TextParams params) {
        List<Component> rendered = CompiledRichText.renderLines(lines, config.services().placeholders(), viewer, viewer, params);
        if (rendered.isEmpty()) return Component.empty();
        if (rendered.size() == 1) return rendered.getFirst();
        var builder = Component.text();
        for (int i = 0, n = rendered.size(); i < n; i++) {
            if (i > 0) builder.appendNewline();
            builder.append(rendered.get(i));
        }
        return builder.build();
    }
}

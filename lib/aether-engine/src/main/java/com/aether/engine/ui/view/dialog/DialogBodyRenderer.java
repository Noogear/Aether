package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.dialog.DialogElements.BodyBranch;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRule;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.CustomBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.ItemBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.NativeAction;
import com.aether.engine.ui.view.dialog.DialogElements.PlainMessageDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.RenderedBody;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import com.aether.engine.ui.view.dialog.DialogFrame.BodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ItemBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.NativeClick;
import com.aether.engine.ui.view.dialog.DialogFrame.TextBodyEntry;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.internal.ViewExecutionContext;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Package-private body renderer supporting clickable {@code plain_message}, {@code item}
 * ({@code item-action-list}), and extensible {@link CustomBodyDisplay} implementations.
 */
final class DialogBodyRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(DialogBodyRenderer.class);

    @FunctionalInterface
    interface BodyClickDispatcher {
        void onBodyClick(
                long frameEpoch, @Nullable String sourceId,
                @Nullable SlotSnapshot slot, @Nullable Entry entry, ActionProgram actions
        );
    }

    private final DialogView.Config config;
    private final Player viewer;
    private final ViewBridge bridge;
    private final ViewSourceStore sources;

    DialogBodyRenderer(DialogView.Config config, Player viewer, ViewBridge bridge, ViewSourceStore sources) {
        this.config = config;
        this.viewer = viewer;
        this.bridge = bridge;
        this.sources = sources;
    }

    List<BodyEntry> renderAll(
            List<BodyRule> rules, long frameEpoch, DialogSession host, BodyClickDispatcher dispatcher
    ) {
        List<BodyEntry> out = new ArrayList<>();
        for (int r = 0, rn = rules.size(); r < rn; r++) {
            BodyRule rule = rules.get(r);
            String sourceId = rule.sourceId();
            if (sourceId == null) {
                renderSingle(out, rule, null, null, null, frameEpoch, host, dispatcher);
                continue;
            }
            List<Entry> entries = sources.entriesOf(sourceId);
            if (entries.isEmpty()) {
                SlotSnapshot emptySnap = new SlotSnapshot(0, 1, ' ', 1, 0, 0, false, false);
                renderSingle(out, rule, sourceId, emptySnap, null, frameEpoch, host, dispatcher);
                continue;
            }
            int offset = sources.windowOffset(sourceId);
            for (int i = 0, n = entries.size(); i < n; i++) {
                Entry entry = entries.get(i);
                SlotSnapshot snap = new SlotSnapshot(i, 1, ' ', n, i, offset + i, true, false);
                renderSingle(out, rule, sourceId, snap, entry, frameEpoch, host, dispatcher);
            }
        }
        return out;
    }

    private void renderSingle(
            List<BodyEntry> out, BodyRule rule, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry,
            long frameEpoch, DialogSession host, BodyClickDispatcher dispatcher
    ) {
        ExecutionContext evalCtx = host.executionContext(sourceId, snap, entry);
        BodyBranch matched = matchBranch(rule.branches(), evalCtx);
        if (matched == null) return;
        ButtonAction action = resolveBodyAction(rule, matched, entry != null);
        TextParams params = ViewExecutionContext.asTextParams(evalCtx);
        BodyDisplay disp = matched.display();
        if (disp instanceof PlainMessageDisplay pm) {
            out.add(buildTextEntry(pm, action, sourceId, snap, entry, params, frameEpoch, dispatcher));
        } else if (disp instanceof ItemBodyDisplay ib) {
            ItemBodyEntry built = buildItemEntry(ib, action, sourceId, snap, entry, params, frameEpoch, dispatcher);
            if (built != null) out.add(built);
        } else if (disp instanceof CustomBodyDisplay custom) {
            var renderCtx = new LiveBodyRenderContext(sourceId, snap, entry, evalCtx, params, frameEpoch, host, dispatcher);
            List<RenderedBody> rendered = custom.render(renderCtx);
            for (int i = 0, n = rendered.size(); i < n; i++) {
                RenderedBody rb = rendered.get(i);
                out.add(TextBodyEntry.plain(rb.contents(), rb.width()));
            }
        }
    }

    private TextBodyEntry buildTextEntry(
            PlainMessageDisplay pm, ButtonAction action, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry,
            TextParams params, long frameEpoch, BodyClickDispatcher dispatcher
    ) {
        Component text = evalLinesJoined(pm.contents(), params);
        Component tooltip = pm.tooltip().isEmpty() ? null : evalLinesJoined(pm.tooltip(), params);
        return attachAction(text, pm.width(), tooltip, action, sourceId, snap, entry, params, frameEpoch, dispatcher);
    }

    private @Nullable ItemBodyEntry buildItemEntry(
            ItemBodyDisplay ib, ButtonAction action, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry,
            TextParams params, long frameEpoch, BodyClickDispatcher dispatcher
    ) {
        ItemStack item = bridge.renderItem(ib.item(), entry, config.services().items(),
                config.services().placeholders(), viewer, params);
        if (item == null || item.isEmpty()) {
            LOGGER.warn("Dialog '{}' skipped empty item body for viewer {}", config.menuId(), viewer.getUniqueId());
            return null;
        }
        TextBodyEntry desc = buildItemDescription(ib, item, action, sourceId, snap, entry, params, frameEpoch, dispatcher);
        return new ItemBodyEntry(item, desc, ib.showDecorations(), ib.showTooltip(), ib.width(), ib.height());
    }

    private @Nullable TextBodyEntry buildItemDescription(
            ItemBodyDisplay ib, ItemStack item, ButtonAction action, @Nullable String sourceId,
            @Nullable SlotSnapshot snap, @Nullable Entry entry,
            TextParams params, long frameEpoch, BodyClickDispatcher dispatcher
    ) {
        PlainMessageDisplay rawDesc = ib.description();
        List<CompiledRichText> tipLines = (rawDesc != null && !rawDesc.tooltip().isEmpty())
                ? rawDesc.tooltip() : ib.tooltip();
        Component tooltip = tipLines.isEmpty() ? null : evalLinesJoined(tipLines, params);
        if (rawDesc != null) {
            Component text = evalLinesJoined(rawDesc.contents(), params);
            return attachAction(text, rawDesc.width(), tooltip, action, sourceId, snap, entry, params, frameEpoch, dispatcher);
        }
        if (action.isEmpty() && tooltip == null) return null;
        Component fallbackName = fallbackItemLabel(item, params);
        return attachAction(
                fallbackName, DialogTemplate.DEFAULT_TEXT_WIDTH, tooltip,
                action, sourceId, snap, entry, params, frameEpoch, dispatcher
        );
    }

    private TextBodyEntry attachAction(
            Component contents, int width, @Nullable Component tooltip, ButtonAction action,
            @Nullable String sourceId, @Nullable SlotSnapshot snap, @Nullable Entry entry,
            TextParams params, long frameEpoch, BodyClickDispatcher dispatcher
    ) {
        if (action instanceof NativeAction na) {
            NativeClick click = new NativeClick(na.kind(), evalPlain(na.value(), params));
            return new TextBodyEntry(contents, width, tooltip, click, null);
        }
        ActionProgram prog = action instanceof ServerActions sa ? sa.program() : ActionProgram.EMPTY;
        if (prog.isEmpty()) {
            return new TextBodyEntry(contents, width, tooltip, null, null);
        }
        Consumer<Player> click = ignored -> dispatcher.onBodyClick(frameEpoch, sourceId, snap, entry, prog);
        return new TextBodyEntry(contents, width, tooltip, null, click);
    }

    private static Component fallbackItemLabel(ItemStack item, TextParams params) {
        Component paramName = params.component("item.name");
        if (paramName != null) return paramName;
        if (Bukkit.getServer() != null) return item.effectiveName();
        return Component.text(item.getType().name());
    }

    private static ButtonAction resolveBodyAction(BodyRule rule, BodyBranch matched, boolean hasItem) {
        if (matched.explicitActions()) return matched.action();
        if (!matched.action().isEmpty()) return matched.action();
        return (rule.isDataSource() && !hasItem) ? ServerActions.EMPTY : rule.fallbackAction();
    }

    private static @Nullable BodyBranch matchBranch(List<BodyBranch> branches, ExecutionContext ctx) {
        for (int i = 0, n = branches.size(); i < n; i++) {
            BodyBranch branch = branches.get(i);
            if (branch.condition().test(ctx)) return branch;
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
        List<Component> rendered = CompiledRichText.renderLines(
                lines, config.services().placeholders(), viewer, viewer, params
        );
        if (rendered.isEmpty()) return Component.empty();
        if (rendered.size() == 1) return rendered.getFirst();
        var builder = Component.text();
        for (int i = 0, n = rendered.size(); i < n; i++) {
            if (i > 0) builder.appendNewline();
            builder.append(rendered.get(i));
        }
        return builder.build();
    }

    private final class LiveBodyRenderContext implements BodyRenderContext {
        private final @Nullable String sourceId;
        private final @Nullable SlotSnapshot snap;
        private final @Nullable Entry entry;
        private final ExecutionContext evalCtx;
        private final TextParams params;
        private final long frameEpoch;
        private final DialogSession host;
        private final BodyClickDispatcher dispatcher;

        LiveBodyRenderContext(
                @Nullable String sourceId, @Nullable SlotSnapshot snap, @Nullable Entry entry,
                ExecutionContext evalCtx, TextParams params, long frameEpoch,
                DialogSession host, BodyClickDispatcher dispatcher
        ) {
            this.sourceId = sourceId;
            this.snap = snap;
            this.entry = entry;
            this.evalCtx = evalCtx;
            this.params = params;
            this.frameEpoch = frameEpoch;
            this.host = host;
            this.dispatcher = dispatcher;
        }

        @Override public Player viewer() { return viewer; }
        @Override public String menuId() { return config.menuId(); }
        @Override public @Nullable ItemRegistry items() { return config.services().items(); }
        @Override public @Nullable PlaceholderService placeholders() { return config.services().placeholders(); }
        @Override public boolean testCondition(ConditionExpr condition) { return condition.test(evalCtx); }
        @Override public Component renderText(CompiledRichText text) { return evalComp(text, params); }
        @Override public String renderPlain(CompiledRichText text) { return evalPlain(text, params); }
        @Override public @Nullable Component resolveParamComponent(String key) { return params.component(key); }
        @Override public @Nullable String resolveParamString(String key) { return params.string(key); }
        @Override public List<Entry> sourceEntries(String id) { return sources.entriesOf(id); }
        @Override public int sourceWindowOffset(String id) { return sources.windowOffset(id); }

        @Override
        public List<Component> renderLines(List<CompiledRichText> lines) {
            return CompiledRichText.renderLines(lines, config.services().placeholders(), viewer, viewer, params);
        }

        @Override
        public @Nullable ItemStack renderItem(ItemSpec spec) {
            return bridge.renderItem(spec, entry, config.services().items(), config.services().placeholders(), viewer, params);
        }

        @Override
        public BodyRenderContext withRow(String rowSourceId, Entry rowEntry, int index, int count, int globalIndex) {
            SlotSnapshot rowSnap = new SlotSnapshot(index, 1, ' ', count, index, globalIndex, true, false);
            ExecutionContext rowCtx = host.executionContext(rowSourceId, rowSnap, rowEntry);
            TextParams rowParams = ViewExecutionContext.asTextParams(rowCtx);
            return new LiveBodyRenderContext(rowSourceId, rowSnap, rowEntry, rowCtx, rowParams, frameEpoch, host, dispatcher);
        }

        @Override
        public @Nullable ClickEvent<?> clickEvent(ButtonAction action) {
            if (action.isEmpty()) return null;
            if (action instanceof NativeAction na) {
                return DialogPaperAssembler.buildStaticClick(new NativeClick(na.kind(), evalPlain(na.value(), params)));
            }
            if (action instanceof ServerActions sa && !sa.isEmpty()) {
                Duration life = Duration.ofSeconds(config.template().options().lifetimeSeconds());
                return bridge.createCallbackClick(
                        ignored -> dispatcher.onBodyClick(frameEpoch, sourceId, snap, entry, sa.program()),
                        life
                );
            }
            return null;
        }
    }
}

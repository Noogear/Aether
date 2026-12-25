package com.aether.engine.ui.view.container;

import com.aether.core.execution.ExecutionContext;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.internal.ViewExecutionContext;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Package-private declarative container renderer responsible for frame-coalesced title updates,
 * static-slot caching, branch condition evaluation, item materialization, and slot click binding.
 */
final class ContainerRenderer {

    /** Minimal read-only host view supplied by {@link ContainerSession} during frame painting. */
    interface RenderHost {
        String activeLayoutId();
        boolean isArmed(int slot);
        default void beginFrame() {}
        default void endFrame() {}
        ExecutionContext executionContext(@Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable Entry entry);
        TextParams paramsFor(@Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable Entry entry);
        void handleSlotClick(
                MenuClick click, @Nullable String sourceId, SlotSnapshot snap,
                @Nullable Entry entry, UiAction.Script script
        );
    }

    private final ContainerView.Config config;
    private final Player viewer;
    private final ViewBridge bridge;
    private final ViewSourceStore sources;
    private boolean[] staticPainted = new boolean[0];
    private boolean[] lastArmed = new boolean[0];
    private @Nullable ItemStack[] lastItems = new ItemStack[0];
    private @Nullable Entry[] lastEntries = new Entry[0];
    private UiAction.@Nullable Script[] lastScripts = new UiAction.Script[0];
    private @Nullable Component lastTitle;

    ContainerRenderer(
            ContainerView.Config config, Player viewer, ViewBridge bridge, ViewSourceStore sources
    ) {
        this.config = config;
        this.viewer = viewer;
        this.bridge = bridge;
        this.sources = sources;
    }

    void invalidateStatic(int size) {
        staticPainted = new boolean[size];
        lastArmed = new boolean[size];
        lastItems = new ItemStack[size];
        lastEntries = new Entry[size];
        lastScripts = new UiAction.Script[size];
    }

    Component resetFrameAndRenderTitle(int size, RenderHost host) {
        invalidateStatic(size);
        lastTitle = renderTitle(host);
        return lastTitle;
    }

    void renderFrame(
            MenuSession live, MenuLayout layout, char @Nullable [] onlySymbols,
            boolean allowTitleUpdate, RenderHost host
    ) {
        PlaceholderEvalScope.run(() -> {
            host.beginFrame();
            try {
                char[] symbols = onlySymbols != null ? onlySymbols : layout.symbols();
                boolean forced = onlySymbols != null;
                for (char sym : symbols) paintSymbol(live, layout, sym, forced, host);
                if (allowTitleUpdate) {
                    Component nextTitle = renderTitle(host);
                    if (!nextTitle.equals(lastTitle)) {
                        lastTitle = nextTitle;
                        live.updateTitle(nextTitle);
                        return;
                    }
                }
                live.broadcastChanges();
            } finally {
                host.endFrame();
            }
        });
    }

    private Component renderTitle(RenderHost host) {
        return config.template().titleFor(host.activeLayoutId()).render(
                config.services().placeholders(), viewer, viewer, host.paramsFor(null, null, null)
        );
    }

    private void paintSymbol(MenuSession live, MenuLayout layout, char sym, boolean forced, RenderHost host) {
        ContainerTemplate.SlotRule rule = config.template().slotRule(sym);
        int[] slots = layout.slotsOf(sym);
        if (rule == null || slots.length == 0) return;
        int offset = sources.windowOffset(rule.sourceId());
        for (int i = 0; i < slots.length; i++) {
            int rawSlot = slots[i];
            if (rule.staticSlot() && !forced && staticPainted[rawSlot]) continue;
            Entry entry = sources.entryAt(rule.sourceId(), i);
            SlotSnapshot snap = new SlotSnapshot(
                    rawSlot, layout.columns(), sym, slots.length, i, offset + i, entry != null, host.isArmed(rawSlot)
            );
            paintSingleSlot(live, rule, snap, entry, host);
            if (rule.staticSlot()) staticPainted[rawSlot] = true;
        }
    }

    private void paintSingleSlot(
            MenuSession live, ContainerTemplate.SlotRule rule, SlotSnapshot snap, @Nullable Entry entry, RenderHost host
    ) {
        ExecutionContext evalCtx = host.executionContext(rule.sourceId(), snap, entry);
        TextParams params = ViewExecutionContext.asTextParams(evalCtx);
        ContainerTemplate.IconBranch matched = matchBranch(rule.branches(), evalCtx);
        int rawSlot = snap.raw();
        if (matched == null) {
            clearCachedSlot(live, rawSlot);
            return;
        }
        ItemStack icon = renderBranchItem(matched.display(), entry, params);
        UiAction.Script script = resolveSlotScript(rule, matched, snap.hasItem());
        if (isSlotUnchanged(rawSlot, snap.armed(), script, entry, icon)) return;
        storeSlotCache(rawSlot, snap.armed(), icon, entry, script);
        boolean hasNative = entry != null && entry.nativeClick() != null;
        live.setSlot(rawSlot, icon, (script.isEmpty() && !hasNative)
                ? null : click -> host.handleSlotClick(click, rule.sourceId(), snap, entry, script));
    }

    private void clearCachedSlot(MenuSession live, int rawSlot) {
        if (rawSlot < lastItems.length && lastItems[rawSlot] == null
                && lastScripts[rawSlot] == null && lastEntries[rawSlot] == null) {
            return;
        }
        live.clearSlotWithHandler(rawSlot);
        storeSlotCache(rawSlot, false, null, null, null);
    }

    private boolean isSlotUnchanged(
            int rawSlot, boolean armed, UiAction.Script script, @Nullable Entry entry, @Nullable ItemStack icon
    ) {
        if (rawSlot >= lastItems.length
                || lastArmed[rawSlot] != armed
                || lastScripts[rawSlot] != script
                || lastEntries[rawSlot] != entry) {
            return false;
        }
        ItemStack prev = lastItems[rawSlot];
        if (prev == icon) return true;
        return prev != null && icon != null && org.bukkit.Bukkit.getServer() != null && prev.equals(icon);
    }

    private void storeSlotCache(
            int rawSlot, boolean armed, @Nullable ItemStack icon, @Nullable Entry entry, UiAction.@Nullable Script script
    ) {
        if (rawSlot >= lastItems.length) return;
        lastArmed[rawSlot] = armed;
        lastItems[rawSlot] = icon;
        lastEntries[rawSlot] = entry;
        lastScripts[rawSlot] = script;
    }

    private @Nullable ItemStack renderBranchItem(ItemSpec spec, @Nullable Entry entry, TextParams params) {
        if (spec.isAir()) return null;
        var svc = config.services();
        return bridge.renderItem(spec, entry, svc.items(), svc.placeholders(), viewer, params);
    }

    private static UiAction.Script resolveSlotScript(
            ContainerTemplate.SlotRule rule, ContainerTemplate.IconBranch matched, boolean hasItem
    ) {
        if (matched.explicitActions()) return matched.actions();
        if (!matched.actions().isEmpty()) return matched.actions();
        return (rule.isDataSource() && !hasItem) ? UiAction.Script.EMPTY : rule.fallbackActions();
    }

    private static ContainerTemplate.@Nullable IconBranch matchBranch(
            List<ContainerTemplate.IconBranch> branches, ExecutionContext ctx
    ) {
        for (int i = 0, n = branches.size(); i < n; i++) {
            ContainerTemplate.IconBranch branch = branches.get(i);
            if (branch.condition().test(ctx)) return branch;
        }
        return null;
    }
}

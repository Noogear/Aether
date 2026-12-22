package com.aether.engine.ui.view.container;

import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.internal.ViewParams;
import com.aether.engine.ui.view.internal.ViewParams.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewCondition;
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
        ViewParams paramsFor(@Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable Entry entry);
        void handleSlotClick(
                MenuClick click, @Nullable String sourceId, SlotSnapshot snap,
                @Nullable Entry entry, ViewAction.Script script
        );
    }

    private final ContainerView.Config config;
    private final Player viewer;
    private final ViewBridge bridge;
    private final ViewSourceStore sources;
    private boolean[] staticPainted = new boolean[0];
    private @Nullable Component lastTitle;

    ContainerRenderer(
            ContainerView.Config config, Player viewer, ViewBridge bridge, ViewSourceStore sources
    ) {
        this.config = config;
        this.viewer = viewer;
        this.bridge = bridge;
        this.sources = sources;
    }

    void invalidateStatic(int size) { staticPainted = new boolean[size]; }

    Component resetFrameAndRenderTitle(int size, RenderHost host) {
        staticPainted = new boolean[size];
        lastTitle = renderTitle(host);
        return lastTitle;
    }

    void renderFrame(
            MenuSession live, MenuLayout layout, char @Nullable [] onlySymbols,
            boolean allowTitleUpdate, RenderHost host
    ) {
        PlaceholderEvalScope.run(() -> {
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
        ViewParams params = host.paramsFor(rule.sourceId(), snap, entry);
        ViewCondition.EvalContext evalCtx = new ViewCondition.EvalContext(
                config.services().placeholders(), viewer, params, config.services().permissionChecker()
        );
        ContainerTemplate.IconBranch matched = matchBranch(rule.branches(), evalCtx);
        if (matched == null) {
            live.clearSlotWithHandler(snap.raw());
            return;
        }
        ItemStack icon = renderBranchItem(matched.display(), entry, params);
        ViewAction.Script script = resolveSlotScript(rule, matched, snap.hasItem());
        boolean hasNative = entry != null && entry.nativeClick() != null;
        live.setSlot(snap.raw(), icon, (script.isEmpty() && !hasNative)
                ? null : click -> host.handleSlotClick(click, rule.sourceId(), snap, entry, script));
    }

    private @Nullable ItemStack renderBranchItem(ItemSpec spec, @Nullable Entry entry, ViewParams params) {
        if (spec.isAir()) return null;
        var svc = config.services();
        return bridge.renderItem(spec, entry, svc.items(), svc.placeholders(), viewer, params);
    }

    private static ViewAction.Script resolveSlotScript(
            ContainerTemplate.SlotRule rule, ContainerTemplate.IconBranch matched, boolean hasItem
    ) {
        if (matched.explicitActions()) return matched.actions();
        if (!matched.actions().isEmpty()) return matched.actions();
        return (rule.isDataSource() && !hasItem) ? ViewAction.Script.EMPTY : rule.fallbackActions();
    }

    private static ContainerTemplate.@Nullable IconBranch matchBranch(
            List<ContainerTemplate.IconBranch> branches, ViewCondition.EvalContext ctx
    ) {
        for (int i = 0, n = branches.size(); i < n; i++) {
            ContainerTemplate.IconBranch branch = branches.get(i);
            if (branch.condition().test(ctx)) return branch;
        }
        return null;
    }
}

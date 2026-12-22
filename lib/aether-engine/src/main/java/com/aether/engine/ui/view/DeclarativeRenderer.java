package com.aether.engine.ui.view;

import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.DeclarativeParams.SlotSnapshot;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Package-private declarative view renderer responsible for frame-coalesced title updates,
 * static-slot caching, branch condition evaluation, item materialization, and slot click binding.
 */
final class DeclarativeRenderer {

    /** Minimal read-only host view supplied by {@link DeclarativeSession} during frame painting. */
    interface RenderHost {
        String activeLayoutId();
        boolean isArmed(int slot);
        DeclarativeParams paramsFor(@Nullable String sourceId, @Nullable SlotSnapshot slot, @Nullable MenuItemEntry entry);
        void handleSlotClick(
                MenuClick click, @Nullable String sourceId, SlotSnapshot snap,
                @Nullable MenuItemEntry entry, MenuAction.Script script
        );
    }

    private final DeclarativeMenu.Config config;
    private final Player viewer;
    private final DeclarativeBridge bridge;
    private final DeclarativeSourceStore sources;
    private boolean[] staticPainted = new boolean[0];
    private @Nullable Component lastTitle;

    DeclarativeRenderer(
            DeclarativeMenu.Config config,
            Player viewer,
            DeclarativeBridge bridge,
            DeclarativeSourceStore sources
    ) {
        this.config = config;
        this.viewer = viewer;
        this.bridge = bridge;
        this.sources = sources;
    }

    void invalidateStatic(int size) {
        staticPainted = new boolean[size];
    }

    Component resetFrameAndRenderTitle(int size, RenderHost host) {
        staticPainted = new boolean[size];
        lastTitle = renderTitle(host);
        return lastTitle;
    }

    void renderFrame(
            MenuSession live,
            MenuLayout layout,
            char @Nullable [] onlySymbols,
            boolean allowTitleUpdate,
            RenderHost host
    ) {
        PlaceholderEvalScope.run(() -> {
            char[] symbols = onlySymbols != null ? onlySymbols : layout.symbols();
            boolean forced = onlySymbols != null;
            for (char sym : symbols) {
                paintSymbol(live, layout, sym, forced, host);
            }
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
        MenuTemplate.SlotRule rule = config.template().slotRule(sym);
        int[] slots = layout.slotsOf(sym);
        if (rule == null || slots.length == 0) return;
        int offset = sources.pageOffset(rule.sourceId(), slots.length);
        for (int i = 0; i < slots.length; i++) {
            int rawSlot = slots[i];
            if (rule.staticSlot() && !forced && staticPainted[rawSlot]) continue;
            MenuItemEntry entry = sources.entryAt(rule.sourceId(), i);
            SlotSnapshot snap = new SlotSnapshot(
                    rawSlot, layout.columns(), sym, slots.length, i, offset + i, entry != null, host.isArmed(rawSlot)
            );
            paintSingleSlot(live, rule, snap, entry, host);
            if (rule.staticSlot()) staticPainted[rawSlot] = true;
        }
    }

    private void paintSingleSlot(
            MenuSession live, MenuTemplate.SlotRule rule, SlotSnapshot snap, @Nullable MenuItemEntry entry, RenderHost host
    ) {
        DeclarativeParams params = host.paramsFor(rule.sourceId(), snap, entry);
        MenuCondition.EvalContext evalCtx = new MenuCondition.EvalContext(
                config.services().placeholders(), viewer, params, config.services().permissionChecker()
        );
        MenuTemplate.IconBranch matched = matchBranch(rule.branches(), evalCtx);
        if (matched == null) {
            live.clearSlotWithHandler(snap.raw());
            return;
        }
        ItemStack icon = renderBranchItem(matched.display(), entry, params);
        MenuAction.Script script = resolveSlotScript(rule, matched, snap.hasItem());
        boolean hasNative = entry != null && entry.nativeClick() != null;
        live.setSlot(snap.raw(), icon, (script.isEmpty() && !hasNative)
                ? null : click -> host.handleSlotClick(click, rule.sourceId(), snap, entry, script));
    }

    private @Nullable ItemStack renderBranchItem(ItemSpec spec, @Nullable MenuItemEntry entry, DeclarativeParams params) {
        if (spec.isAir()) return null;
        var svc = config.services();
        return bridge.renderItem(spec, entry, svc.items(), svc.placeholders(), viewer, params);
    }

    private static MenuAction.Script resolveSlotScript(
            MenuTemplate.SlotRule rule, MenuTemplate.IconBranch matched, boolean hasItem
    ) {
        if (matched.explicitActions()) return matched.actions();
        if (!matched.actions().isEmpty()) return matched.actions();
        return (rule.isDataSource() && !hasItem) ? MenuAction.Script.EMPTY : rule.fallbackActions();
    }

    private static MenuTemplate.@Nullable IconBranch matchBranch(
            List<MenuTemplate.IconBranch> branches, MenuCondition.EvalContext ctx
    ) {
        for (int i = 0, n = branches.size(); i < n; i++) {
            MenuTemplate.IconBranch branch = branches.get(i);
            if (branch.condition().test(ctx)) return branch;
        }
        return null;
    }
}

package com.aether.engine.ui.view;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.view.DeclarativeParams.MenuMeta;
import com.aether.engine.ui.view.DeclarativeParams.SlotSnapshot;
import com.aether.engine.ui.view.DeclarativeParams.ViewState;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import com.aether.engine.ui.view.MenuDataSource.MenuViewContext;
import com.aether.engine.ui.view.MenuDataSource.PrevMenuSnapshot;
import it.unimi.dsi.fastutil.chars.CharOpenHashSet;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Package-private pure in-memory session state store owning layout selection, table variables,
 * dirty-redraw coalescing, {@link SlotConfirmTracker} arming, and immutable parameter snapshots.
 */
final class DeclarativeState {

    enum DirtyLevel { NONE, SYMBOLS, FULL_RENDER, FULL_RELOAD }

    record DirtyDrain(DirtyLevel level, char @Nullable [] symbols) {}

    private final Player viewer;
    private final DeclarativeMenu.Config config;
    private final DeclarativeSourceStore sources;
    private final PrevMenuSnapshot prevSnapshot;
    private final SlotConfirmTracker armTracker;
    private final Map<String, String> vars = new LinkedHashMap<>();
    private final Set<String> untrustedVars = new LinkedHashSet<>();
    private final CharOpenHashSet dirtySymbols = new CharOpenHashSet();
    private String activeLayoutId;
    private int refreshCount;
    private DirtyLevel dirtyLevel = DirtyLevel.NONE;

    DeclarativeState(
            Player viewer,
            DeclarativeMenu.Config config,
            DeclarativeSourceStore sources,
            PrevMenuSnapshot prevSnapshot,
            LongSupplier nanoClock
    ) {
        this.viewer = viewer;
        this.config = config;
        this.sources = sources;
        this.prevSnapshot = prevSnapshot;
        this.activeLayoutId = config.initialLayout();
        this.armTracker = new SlotConfirmTracker(SlotConfirmTracker.DEFAULT_WINDOW_MS, nanoClock);
        initVars();
    }

    String activeLayoutId() { return activeLayoutId; }
    int refreshCount() { return refreshCount; }
    void incrementRefreshCount() { refreshCount++; }
    Map<String, String> varsSnapshot() { return Map.copyOf(vars); }
    @Nullable String var(String key) { return vars.get(key); }
    boolean isArmed(int slot) { return armTracker.isArmed(slot); }
    int armedSlot() { return armTracker.armedSlot(); }
    int disarmQuietly() { return armTracker.disarmQuietly(); }
    boolean isDirty() { return dirtyLevel != DirtyLevel.NONE; }

    MenuLayout activeLayout() {
        MenuLayout layout = config.template().layout(activeLayoutId);
        return layout != null ? layout : config.template().defaultLayout();
    }

    @Nullable String resolveSourceId(@Nullable String explicit) {
        return explicit != null ? explicit : config.template().primarySourceFor(activeLayoutId);
    }

    void markDirty(DirtyLevel level, char @Nullable [] symbols) {
        if (level.ordinal() > dirtyLevel.ordinal()) dirtyLevel = level;
        if (level == DirtyLevel.SYMBOLS && symbols != null) {
            for (char c : symbols) dirtySymbols.add(c);
        }
    }

    DirtyDrain drainDirty() {
        DirtyLevel level = dirtyLevel;
        char[] targets = level == DirtyLevel.SYMBOLS ? dirtySymbols.toCharArray() : null;
        dirtyLevel = DirtyLevel.NONE;
        dirtySymbols.clear();
        return new DirtyDrain(level, targets);
    }

    void setVar(String key, String value, boolean untrusted) {
        vars.put(key, value);
        if (untrusted) untrustedVars.add(key);
        else untrustedVars.remove(key);
        markDirty(DirtyLevel.FULL_RELOAD, null);
    }

    void toggleVar(String key) {
        String next = "true".equalsIgnoreCase(vars.getOrDefault(key, "false")) ? "false" : "true";
        setVar(key, next, false);
    }

    void incVar(String key, double delta, boolean integerStep, double min, double max) {
        Double cur = MenuCondition.parseFiniteDouble(vars.getOrDefault(key, "0").strip());
        double next = Math.max(min, Math.min(max, (cur != null ? cur : 0.0D) + delta));
        String formatted = (integerStep && next == Math.rint(next)) ? String.valueOf((long) next) : String.valueOf(next);
        setVar(key, formatted, false);
    }

    boolean switchLayout(String tabId) {
        if (config.template().layout(tabId) == null || tabId.equals(activeLayoutId)) return false;
        activeLayoutId = tabId;
        armTracker.disarmQuietly();
        markDirty(DirtyLevel.FULL_RELOAD, null);
        return true;
    }

    void armSlot(int slot, long windowMillis) {
        int prev = armTracker.arm(slot, windowMillis);
        MenuLayout layout = activeLayout();
        if (prev >= 0) {
            markDirty(DirtyLevel.SYMBOLS, new char[]{layout.symbolAt(prev)});
        }
        markDirty(DirtyLevel.SYMBOLS, new char[]{layout.symbolAt(slot)});
    }

    void clearForeignArm(int clickedSlot) {
        int prevArmed = armTracker.armedSlot();
        if (prevArmed >= 0 && prevArmed != clickedSlot) {
            char prevSym = activeLayout().symbolAt(prevArmed);
            armTracker.disarmQuietly();
            markDirty(DirtyLevel.SYMBOLS, new char[]{prevSym});
        }
    }

    MenuViewContext viewContextFor(QueryFilterState filter) {
        return new MenuViewContext(viewer, config.menuId(), activeLayoutId, filter, config.args(), vars, prevSnapshot);
    }

    PrevMenuSnapshot captureSnapshot() {
        String primary = config.template().primarySourceFor(activeLayoutId);
        return new PrevMenuSnapshot(
                config.menuId(), activeLayoutId, primary != null ? sources.pageOf(primary) : 1, config.args(), vars
        );
    }

    DeclarativeParams paramsFor(
            @Nullable String sourceId, @Nullable SlotSnapshot slot,
            @Nullable MenuItemEntry entry, @Nullable MenuClick click
    ) {
        String effectiveSrc = sourceId != null ? sourceId : config.template().primarySourceFor(activeLayoutId);
        return new DeclarativeParams(buildViewState(), effectiveSrc, slot, entry, click);
    }

    boolean canGoBack() {
        MenuNavHub hub = config.services().navHub();
        return (hub != null && hub.canGoBack(viewer.getUniqueId())) || config.services().onBack() != null;
    }

    private ViewState buildViewState() {
        MenuNavHub hub = config.services().navHub();
        int depth = hub != null ? Math.max(1, hub.depth(viewer.getUniqueId())) : 1;
        MenuMeta meta = new MenuMeta(
                config.menuId(), activeLayout().kind(), activeLayoutId, config.template().layouts().size(),
                refreshCount, canGoBack(), depth
        );
        return new ViewState(meta, viewer, config.args(), vars, untrustedVars, prevSnapshot, sources::snapshot);
    }

    private void initVars() {
        vars.putAll(config.initialVars());
        var ph = config.services().placeholders();
        for (var entry : config.template().vars().entrySet()) {
            if (vars.containsKey(entry.getKey())) continue;
            vars.put(entry.getKey(), entry.getValue().renderPlain(ph, viewer, viewer, paramsFor(null, null, null, null)));
        }
    }
}

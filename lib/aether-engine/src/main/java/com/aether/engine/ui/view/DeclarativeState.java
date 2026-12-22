package com.aether.engine.ui.view;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.view.DeclarativeMenu.Services;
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
 * Package-private unified in-memory view state store shared by both Chest ({@link DeclarativeSession})
 * and Paper Dialog ({@link DeclarativeDialogSession}) sessions: owns layout selection, variables,
 * form draft inputs, dirty-redraw coalescing, {@link SlotConfirmTracker} arming, and parameter snapshots.
 */
final class DeclarativeState {

    enum DirtyLevel { NONE, SYMBOLS, FULL_RENDER, FULL_RELOAD }

    record DirtyDrain(DirtyLevel level, char @Nullable [] symbols) {}

    private record ViewSpec(
            ViewTemplate template, String menuId, String initialLayout,
            Map<String, String> args, Map<String, String> initialVars, Services services
    ) {}

    private final Player viewer;
    private final ViewSpec spec;
    private final DeclarativeSourceStore sources;
    private final PrevMenuSnapshot prevSnapshot;
    private final SlotConfirmTracker armTracker;
    private final Map<String, String> vars = new LinkedHashMap<>();
    private final Set<String> untrustedVars = new LinkedHashSet<>();
    private final Map<String, String> inputs = new LinkedHashMap<>();
    private final CharOpenHashSet dirtySymbols = new CharOpenHashSet();
    private String activeLayoutId;
    private int refreshCount;
    private DirtyLevel dirtyLevel = DirtyLevel.NONE;

    private DeclarativeState(
            Player viewer, ViewSpec spec, DeclarativeSourceStore sources,
            PrevMenuSnapshot prevSnapshot, LongSupplier nanoClock
    ) {
        this.viewer = viewer;
        this.spec = spec;
        this.sources = sources;
        this.prevSnapshot = prevSnapshot;
        this.activeLayoutId = spec.initialLayout();
        this.armTracker = new SlotConfirmTracker(SlotConfirmTracker.DEFAULT_WINDOW_MS, nanoClock);
        initVars(spec.initialVars());
    }

    static DeclarativeState forChest(
            Player viewer, DeclarativeMenu.Config config, DeclarativeSourceStore sources,
            PrevMenuSnapshot prevSnapshot, LongSupplier nanoClock
    ) {
        ViewSpec view = new ViewSpec(config.template(), config.menuId(), config.initialLayout(),
                config.args(), config.initialVars(), config.services());
        return new DeclarativeState(viewer, view, sources, prevSnapshot, nanoClock);
    }

    static DeclarativeState forDialog(
            Player viewer, DeclarativeDialog.Config config, DeclarativeSourceStore sources,
            PrevMenuSnapshot prevSnapshot, LongSupplier nanoClock
    ) {
        ViewSpec view = new ViewSpec(config.template(), config.menuId(), config.initialLayout(),
                config.args(), config.initialVars(), config.services());
        return new DeclarativeState(viewer, view, sources, prevSnapshot, nanoClock);
    }

    String activeLayoutId() { return activeLayoutId; }
    int refreshCount() { return refreshCount; }
    void incrementRefreshCount() { refreshCount++; }
    Map<String, String> varsSnapshot() { return Map.copyOf(vars); }
    Map<String, String> inputsSnapshot() { return Map.copyOf(inputs); }
    @Nullable String var(String key) { return vars.get(key); }
    boolean isArmed(int slot) { return armTracker.isArmed(slot); }
    int disarmQuietly() { return armTracker.disarmQuietly(); }
    boolean isDirty() { return dirtyLevel != DirtyLevel.NONE; }

    MenuLayout activeChestLayout() {
        MenuTemplate menu = (MenuTemplate) spec.template();
        MenuLayout layout = menu.layout(activeLayoutId);
        return layout != null ? layout : menu.defaultLayout();
    }

    DialogTemplate.Page activeDialogPage() {
        DialogTemplate dlg = (DialogTemplate) spec.template();
        DialogTemplate.Page page = dlg.page(activeLayoutId);
        return page != null ? page : dlg.defaultPage();
    }

    @Nullable String resolveSourceId(@Nullable String explicit) {
        return explicit != null ? explicit : spec.template().primarySourceFor(activeLayoutId);
    }

    void putInputs(Map<String, String> submitted) {
        if (!submitted.isEmpty()) inputs.putAll(submitted);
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
        if (!spec.template().hasLayout(tabId) || tabId.equals(activeLayoutId)) return false;
        activeLayoutId = tabId;
        armTracker.disarmQuietly();
        markDirty(DirtyLevel.FULL_RELOAD, null);
        return true;
    }

    void armSlot(int slot, long windowMillis) {
        int prev = armTracker.arm(slot, windowMillis);
        MenuLayout layout = activeChestLayout();
        if (prev >= 0) markDirty(DirtyLevel.SYMBOLS, new char[]{layout.symbolAt(prev)});
        markDirty(DirtyLevel.SYMBOLS, new char[]{layout.symbolAt(slot)});
    }

    void clearForeignArm(int clickedSlot) {
        int prevArmed = armTracker.armedSlot();
        if (prevArmed >= 0 && prevArmed != clickedSlot) {
            char prevSym = activeChestLayout().symbolAt(prevArmed);
            armTracker.disarmQuietly();
            markDirty(DirtyLevel.SYMBOLS, new char[]{prevSym});
        }
    }

    MenuViewContext viewContextFor(QueryFilterState filter) {
        return new MenuViewContext(viewer, spec.menuId(), activeLayoutId, filter, spec.args(), vars, prevSnapshot);
    }

    PrevMenuSnapshot captureSnapshot() {
        String primary = spec.template().primarySourceFor(activeLayoutId);
        return new PrevMenuSnapshot(spec.menuId(), activeLayoutId, primary != null ? sources.pageOf(primary) : 1, spec.args(), vars);
    }

    DeclarativeParams paramsFor(
            @Nullable String sourceId, @Nullable SlotSnapshot slot,
            @Nullable MenuItemEntry entry, @Nullable MenuClick click
    ) {
        return new DeclarativeParams(buildViewState(), resolveSourceId(sourceId), slot, entry, click);
    }

    boolean canGoBack() {
        MenuNavHub hub = spec.services().navHub();
        return (hub != null && hub.canGoBack(viewer.getUniqueId())) || spec.services().onBack() != null;
    }

    private ViewState buildViewState() {
        MenuNavHub hub = spec.services().navHub();
        int depth = hub != null ? Math.max(1, hub.depth(viewer.getUniqueId())) : 1;
        ViewTemplate tpl = spec.template();
        MenuKind kind = tpl instanceof MenuTemplate ? activeChestLayout().kind() : null;
        MenuMeta meta = new MenuMeta(
                spec.menuId(), kind, tpl.mode().name(), activeLayoutId, tpl.layoutCount(),
                refreshCount, canGoBack(), depth
        );
        return new ViewState(meta, viewer, spec.args(), vars, untrustedVars, inputs, prevSnapshot, sources::snapshot);
    }

    private void initVars(Map<String, String> initialVars) {
        vars.putAll(initialVars);
        var ph = spec.services().placeholders();
        for (var entry : spec.template().vars().entrySet()) {
            if (vars.containsKey(entry.getKey())) continue;
            vars.put(entry.getKey(), entry.getValue().renderPlain(ph, viewer, viewer, paramsFor(null, null, null, null)));
        }
    }
}

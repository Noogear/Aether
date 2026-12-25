package com.aether.engine.ui.view.internal;

import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.internal.ViewExecutionContext.SlotSnapshot;
import com.aether.engine.ui.view.internal.ViewExecutionContext.ViewMeta;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.SlotConfirmTracker;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Context;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewServices;
import com.aether.engine.ui.view.core.ViewTemplate;
import it.unimi.dsi.fastutil.chars.CharOpenHashSet;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Engine-internal in-memory state store shared across container and dialog view sessions: owns
 * layout selection, variables, form draft inputs, dirty coalescing, slot arming, and immutable
 * {@link ViewExecutionContext} snapshots.
 */
public final class ViewState {

    private static final Logger LOGGER = LoggerFactory.getLogger(ViewState.class);

    /** Coalesced dirty redraw scope accumulated between view render passes. */
    public enum DirtyLevel { NONE, SYMBOLS, FULL_RENDER, FULL_RELOAD }

    /** Drained dirty redraw level together with optional dirty layout symbols. */
    public record DirtyDrain(DirtyLevel level, char @Nullable [] symbols) {}

    /** Construction parameters initializing a shared {@link ViewState} instance. */
    public record ViewSpec(
            ViewTemplate template,
            String menuId,
            String initialLayout,
            Map<String, String> args,
            Map<String, String> initialVars,
            ViewServices services,
            @Nullable Function<String, @Nullable MenuKind> kindLookup
    ) {}

    private final Player viewer;
    private final ViewSpec spec;
    private final ViewSourceStore sources;
    private final PrevSnapshot prevSnapshot;
    private final SlotConfirmTracker armTracker;
    private final Map<String, String> vars = new LinkedHashMap<>();
    private final Set<String> untrustedVars = new LinkedHashSet<>();
    private final Map<String, String> inputs = new LinkedHashMap<>();
    private final CharOpenHashSet dirtySymbols = new CharOpenHashSet();
    private String activeLayoutId;
    private int refreshCount;
    private DirtyLevel dirtyLevel = DirtyLevel.NONE;
    private ViewExecutionContext.@Nullable Snapshot frameSnapshot;

    public ViewState(
            Player viewer, ViewSpec spec, ViewSourceStore sources,
            PrevSnapshot prevSnapshot, LongSupplier nanoClock
    ) {
        this.viewer = viewer;
        this.spec = spec;
        this.sources = sources;
        this.prevSnapshot = prevSnapshot;
        this.activeLayoutId = spec.initialLayout();
        this.armTracker = new SlotConfirmTracker(SlotConfirmTracker.DEFAULT_WINDOW_MS, nanoClock);
        initVars(spec.initialVars());
    }

    public Player viewer() { return viewer; }
    public String menuId() { return spec.menuId(); }
    public ViewServices services() { return spec.services(); }
    public String activeLayoutId() { return activeLayoutId; }
    public int refreshCount() { return refreshCount; }
    public void incrementRefreshCount() { refreshCount++; }
    public Map<String, String> varsSnapshot() { return Map.copyOf(vars); }
    public Map<String, String> inputsSnapshot() { return Map.copyOf(inputs); }
    public @Nullable String var(String key) { return vars.get(key); }
    public boolean isArmed(int slot) { return armTracker.isArmed(slot); }
    public int armedSlot() { return armTracker.armedSlot(); }
    public int disarmQuietly() { return armTracker.disarmQuietly(); }
    public int armSlot(int slot, long windowMillis) { return armTracker.arm(slot, windowMillis); }
    public boolean isDirty() { return dirtyLevel != DirtyLevel.NONE; }

    public @Nullable String resolveSourceId(@Nullable String explicit) {
        return explicit != null ? explicit : spec.template().primarySourceFor(activeLayoutId);
    }

    public void putInputs(Map<String, String> submitted) {
        if (!submitted.isEmpty()) inputs.putAll(submitted);
    }

    public void markDirty(DirtyLevel level, char @Nullable [] symbols) {
        if (level.ordinal() > dirtyLevel.ordinal()) dirtyLevel = level;
        if (level == DirtyLevel.SYMBOLS && symbols != null) {
            for (char c : symbols) dirtySymbols.add(c);
        }
    }

    public DirtyDrain drainDirty() {
        DirtyLevel level = dirtyLevel;
        char[] targets = level == DirtyLevel.SYMBOLS ? dirtySymbols.toCharArray() : null;
        dirtyLevel = DirtyLevel.NONE;
        dirtySymbols.clear();
        return new DirtyDrain(level, targets);
    }

    public void setVar(String key, String value, boolean untrusted) {
        vars.put(key, value);
        if (untrusted) untrustedVars.add(key);
        else untrustedVars.remove(key);
        markDirty(DirtyLevel.FULL_RELOAD, null);
    }

    public String toggleVar(String key) {
        String raw = vars.get(key);
        if (raw != null && !"true".equalsIgnoreCase(raw) && !"false".equalsIgnoreCase(raw)) {
            LOGGER.warn("toggleVar '{}' in view '{}' saw non-boolean value '{}'", key, spec.menuId(), raw);
        }
        String next = "true".equalsIgnoreCase(raw) ? "false" : "true";
        setVar(key, next, false);
        return next;
    }

    public String incVar(String key, double delta, boolean integerStep, double min, double max) {
        String raw = vars.get(key);
        double base = 0.0D;
        if (raw != null) {
            Double cur = ConditionExpr.parseFiniteDouble(raw.strip());
            if (cur == null) {
                LOGGER.warn("incVar '{}' in view '{}' aborted: non-numeric value '{}'", key, spec.menuId(), raw);
                return raw;
            }
            base = cur;
        }
        double next = Math.max(min, Math.min(max, base + delta));
        String formatted = (integerStep && next == Math.rint(next)) ? String.valueOf((long) next) : String.valueOf(next);
        setVar(key, formatted, false);
        return formatted;
    }

    public boolean switchLayout(String tabId) {
        if (!spec.template().hasLayout(tabId) || tabId.equals(activeLayoutId)) return false;
        activeLayoutId = tabId;
        armTracker.disarmQuietly();
        markDirty(DirtyLevel.FULL_RELOAD, null);
        return true;
    }

    public Context viewContextFor(QueryFilterState filter) {
        return new Context(viewer, spec.menuId(), activeLayoutId, filter, spec.args(), vars, prevSnapshot);
    }

    public PrevSnapshot captureSnapshot() {
        String primary = spec.template().primarySourceFor(activeLayoutId);
        return new PrevSnapshot(spec.menuId(), activeLayoutId, primary != null ? sources.pageOf(primary) : 1, spec.args(), vars);
    }

    public void beginFrameSnapshot() {
        frameSnapshot = buildSnapshot();
    }

    public void endFrameSnapshot() {
        frameSnapshot = null;
    }

    public ExecutionContext executionContext(
            @Nullable String sourceId, @Nullable SlotSnapshot slot,
            @Nullable Entry entry, @Nullable MenuClick click
    ) {
        ViewExecutionContext.Snapshot snap = frameSnapshot != null ? frameSnapshot : buildSnapshot();
        return ViewExecutionContext.create(
                snap, resolveSourceId(sourceId), slot, entry, click,
                spec.services().placeholders(), spec.services().permissionChecker()
        );
    }

    public TextParams paramsFor(
            @Nullable String sourceId, @Nullable SlotSnapshot slot,
            @Nullable Entry entry, @Nullable MenuClick click
    ) {
        return ViewExecutionContext.asTextParams(executionContext(sourceId, slot, entry, click));
    }

    public boolean canGoBack() {
        ViewNavHub hub = spec.services().navHub();
        return (hub != null && hub.canGoBack(viewer.getUniqueId())) || spec.services().onBack() != null;
    }

    private ViewExecutionContext.Snapshot buildSnapshot() {
        ViewNavHub hub = spec.services().navHub();
        int depth = hub != null ? hub.depth(viewer.getUniqueId()) : 1;
        ViewTemplate tpl = spec.template();
        MenuKind kind = spec.kindLookup() != null ? spec.kindLookup().apply(activeLayoutId) : null;
        ViewMeta meta = new ViewMeta(
                spec.menuId(), kind, tpl.mode().toUpperCase(Locale.ROOT), activeLayoutId, tpl.layoutCount(),
                refreshCount, canGoBack(), depth
        );
        return new ViewExecutionContext.Snapshot(meta, viewer, spec.args(), vars, untrustedVars, inputs, prevSnapshot, sources::snapshot);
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

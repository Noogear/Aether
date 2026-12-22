package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable declarative YAML menu template compiling table metadata, layouts, per-layout titles,
 * variables, lifecycle events, and canonical {@link SlotRule} definitions.
 */
@ThreadSafe
public final class MenuTemplate implements ViewTemplate {

    public static final String EXTENSION_SOURCE_ID = "@extensions";
    public static final String DEFAULT_LAYOUT_ID = "default";
    public static final String WILDCARD_TITLE_KEY = "*";
    public static final String DEFAULT_TITLE = "Menu";
    public static final long MAX_CLICK_DELAY_MS = 10_000L;

    /** Table-level behavioral options. */
    public record Options(
            String permission,
            long minClickDelayMs,
            String defaultLayout,
            boolean backOnEsc,
            String primarySource
    ) {
        public static final Options DEFAULT = new Options("", MenuScreen.DEFAULT_CLICK_THROTTLE_MS, "", false, "");

        public Options {
            permission = permission == null ? "" : permission.strip();
            minClickDelayMs = Math.max(0L, minClickDelayMs);
            defaultLayout = defaultLayout == null ? "" : defaultLayout.strip();
            primarySource = primarySource == null ? "" : primarySource.strip();
        }
    }

    /** Lifecycle open/close action lists. */
    public record Events(List<MenuAction> open, List<MenuAction> close) {
        public static final Events EMPTY = new Events(List.of(), List.of());

        public Events {
            open = List.copyOf(Objects.requireNonNull(open, "open"));
            close = List.copyOf(Objects.requireNonNull(close, "close"));
        }
    }

    /** Conditional icon variant pairing a pre-compiled {@link MenuCondition}, {@link ItemSpec}, and action script. */
    public record IconBranch(
            MenuCondition condition,
            ItemSpec display,
            MenuAction.Script actions,
            boolean explicitActions
    ) {
        public IconBranch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(display, "display");
            Objects.requireNonNull(actions, "actions");
        }
    }

    /** Canonical lowered rule representing static, conditional, and data-source slots uniformly. */
    public record SlotRule(
            @Nullable String sourceId,
            List<IconBranch> branches,
            MenuAction.Script fallbackActions,
            boolean staticSlot
    ) {
        public SlotRule {
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
            Objects.requireNonNull(fallbackActions, "fallbackActions");
        }

        public static SlotRule ofStatic(ItemSpec spec, MenuAction.Script actions) {
            IconBranch branch = new IconBranch(MenuCondition.ALWAYS_TRUE, spec, actions, !actions.isEmpty());
            return new SlotRule(null, List.of(branch), actions, spec.isStaticFastPath());
        }

        public static SlotRule ofBranches(
                @Nullable String sourceId, List<IconBranch> branches, MenuAction.Script fallbackActions
        ) {
            boolean isStatic = sourceId == null && branches.size() == 1
                    && branches.getFirst().condition() instanceof MenuCondition.Const c && c.value()
                    && branches.getFirst().display().isStaticFastPath();
            return new SlotRule(sourceId, branches, fallbackActions, isStatic);
        }

        public boolean isDataSource() { return sourceId != null; }
        public @Nullable ItemSpec primaryDisplay() { return branches.isEmpty() ? null : branches.getFirst().display(); }
    }

    private final String id;
    private final Options options;
    private final Map<String, CompiledRichText> titles;
    private final Map<String, CompiledRichText> vars;
    private final Events events;
    private final String defaultLayoutId;
    private final Map<String, MenuLayout> layouts;
    private final Char2ObjectOpenHashMap<SlotRule> slotRules;
    private final Map<String, String> primarySourcesByLayout;
    private final Set<String> sourceIds;

    MenuTemplate(
            String id, Options options, Map<String, CompiledRichText> titles,
            Map<String, CompiledRichText> vars, Events events, String defaultLayoutId,
            Map<String, MenuLayout> layouts, Char2ObjectOpenHashMap<SlotRule> slotRules
    ) {
        this.id = id;
        this.options = options;
        this.titles = Collections.unmodifiableMap(new LinkedHashMap<>(titles));
        this.vars = Collections.unmodifiableMap(new LinkedHashMap<>(vars));
        this.events = events;
        this.defaultLayoutId = defaultLayoutId;
        this.layouts = Collections.unmodifiableMap(new LinkedHashMap<>(layouts));
        this.slotRules = slotRules;
        this.sourceIds = collectSourceIds(slotRules);
        this.primarySourcesByLayout = resolvePrimarySources(this.layouts, slotRules, options.primarySource());
    }

    /** Returns the declarative {@link YamlCodec} decoding {@link MenuTemplate} documents. */
    public static YamlCodec<MenuTemplate> codec() {
        return MenuTemplateParser.CODEC;
    }

    /** Parses and validates a {@link MenuTemplate} from {@code root}, throwing on any error. */
    public static MenuTemplate parse(YamlSection root) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        MenuTemplate parsed = parse(root, diagnostics);
        diagnostics.throwIfErrors(root.sourceName());
        return Objects.requireNonNull(parsed);
    }

    /** Parses a {@link MenuTemplate} accumulating all line-aware errors into {@code diagnostics}. */
    public static @Nullable MenuTemplate parse(YamlSection root, ConfigDiagnostics diagnostics) {
        return MenuTemplateParser.parse(Objects.requireNonNull(root, "root"), Objects.requireNonNull(diagnostics, "diagnostics"));
    }

    @Override public String id() { return id; }
    @Override public ViewMode mode() { return ViewMode.CHEST; }
    @Override public String permission() { return options.permission(); }
    @Override public int layoutCount() { return layouts.size(); }
    @Override public boolean hasLayout(String layoutId) { return layouts.containsKey(layoutId); }
    public Options options() { return options; }
    public Map<String, CompiledRichText> titles() { return titles; }
    @Override public Map<String, CompiledRichText> vars() { return vars; }
    public Events events() { return events; }
    @Override public String defaultLayoutId() { return defaultLayoutId; }
    public MenuLayout defaultLayout() { return Objects.requireNonNull(layouts.get(defaultLayoutId)); }
    public @Nullable MenuLayout layout(String tabId) { return layouts.get(tabId); }
    public Map<String, MenuLayout> layouts() { return layouts; }
    public @Nullable SlotRule slotRule(char symbol) { return slotRules.get(symbol); }
    @Override public Set<String> sourceIds() { return sourceIds; }
    public long minClickDelayMs() { return options.minClickDelayMs(); }
    @Override public @Nullable String primarySourceFor(String layoutId) { return primarySourcesByLayout.get(layoutId); }

    public CompiledRichText titleFor(String layoutId) {
        return ViewParseSupport.resolveTitle(titles, layoutId, defaultLayoutId);
    }

    @Override
    public void collectOpenActions(List<MenuAction.OpenMenu> out) {
        ViewTemplate.collectOpenActions(events.open(), out);
        ViewTemplate.collectOpenActions(events.close(), out);
        for (SlotRule rule : slotRules.values()) {
            ViewTemplate.collectOpenActions(rule.fallbackActions().flattenAllActions(), out);
            for (IconBranch b : rule.branches()) ViewTemplate.collectOpenActions(b.actions().flattenAllActions(), out);
        }
    }

    private static Set<String> collectSourceIds(Char2ObjectOpenHashMap<SlotRule> rules) {
        Set<String> ids = new LinkedHashSet<>();
        for (SlotRule rule : rules.values()) {
            if (rule.sourceId() != null) ids.add(rule.sourceId());
        }
        return Set.copyOf(ids);
    }

    private static Map<String, String> resolvePrimarySources(
            Map<String, MenuLayout> layouts, Char2ObjectOpenHashMap<SlotRule> rules, String explicit
    ) {
        Map<String, String> out = new LinkedHashMap<>(layouts.size());
        for (var entry : layouts.entrySet()) {
            MenuLayout layout = entry.getValue();
            String first = null;
            for (int slot = 0, n = layout.size(); slot < n; slot++) {
                SlotRule rule = rules.get(layout.symbolAt(slot));
                if (rule == null || rule.sourceId() == null) continue;
                if (first == null) first = rule.sourceId();
                if (!explicit.isEmpty() && explicit.equals(rule.sourceId())) {
                    first = explicit;
                    break;
                }
            }
            if (first != null) out.put(entry.getKey(), first);
        }
        return Map.copyOf(out);
    }
}

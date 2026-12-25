package com.aether.engine.ui.view.container;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.ui.view.internal.ViewParseSupport;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable declarative container GUI template (chests, hoppers, 3x3 grids, and extensible
 * {@code MenuKind} containers) compiling layouts, per-layout titles, variables, lifecycle events,
 * and canonical {@link SlotRule} definitions.
 */
@ThreadSafe
public final class ContainerTemplate implements ViewTemplate {

    private static final Logger LOGGER = LoggerFactory.getLogger(ContainerTemplate.class);

    public static final String MODE = "container";
    public static final String EXTENSION_SOURCE_ID = "@extensions";
    public static final String DEFAULT_TITLE = "Menu";

    /** Container-level behavioral options. */
    public record Options(
            String permission,
            long minClickDelayMs,
            String defaultLayout,
            boolean backOnEsc,
            String primarySource
    ) {
        public static final Options DEFAULT = new Options("", MenuScreen.DEFAULT_CLICK_THROTTLE_MS, "", false, "");

        public Options {
            permission = Objects.requireNonNull(permission, "permission").strip();
            if (minClickDelayMs < 0L) throw new IllegalArgumentException("minClickDelayMs must be >= 0: " + minClickDelayMs);
            defaultLayout = Objects.requireNonNull(defaultLayout, "defaultLayout").strip();
            primarySource = Objects.requireNonNull(primarySource, "primarySource").strip();
        }
    }

    /** Lifecycle open/close action programs. */
    public record Events(ActionProgram open, ActionProgram close) {
        public static final Events EMPTY = new Events(ActionProgram.EMPTY, ActionProgram.EMPTY);

        public Events {
            Objects.requireNonNull(open, "open");
            Objects.requireNonNull(close, "close");
        }
    }

    /** Conditional icon variant pairing a pre-compiled {@link ConditionExpr}, {@link ItemSpec}, and action script. */
    public record IconBranch(
            ConditionExpr condition,
            ItemSpec display,
            UiAction.Script actions,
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
            int scrollStep,
            List<IconBranch> branches,
            UiAction.Script fallbackActions,
            boolean staticSlot
    ) {
        public SlotRule {
            if (scrollStep < 1) throw new IllegalArgumentException("scrollStep must be >= 1: " + scrollStep);
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
            Objects.requireNonNull(fallbackActions, "fallbackActions");
        }

        public static SlotRule ofStatic(ItemSpec spec, UiAction.Script actions) {
            IconBranch branch = new IconBranch(ConditionExpr.ALWAYS_TRUE, spec, actions, !actions.isEmpty());
            return new SlotRule(null, 1, List.of(branch), actions, spec.isStaticFastPath());
        }

        public static SlotRule ofBranches(
                @Nullable String sourceId, int scrollStep, List<IconBranch> branches, UiAction.Script fallbackActions
        ) {
            boolean isStatic = sourceId == null && branches.size() == 1
                    && branches.getFirst().condition() instanceof ConditionExpr.Const c && c.value()
                    && branches.getFirst().display().isStaticFastPath();
            return new SlotRule(sourceId, scrollStep, branches, fallbackActions, isStatic);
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

    ContainerTemplate(
            String id, Options options, Map<String, CompiledRichText> titles,
            Map<String, CompiledRichText> vars, Events events, String defaultLayoutId,
            Map<String, MenuLayout> layouts, Char2ObjectOpenHashMap<SlotRule> slotRules
    ) {
        this.id = id;
        this.options = options;
        this.titles = titles;
        this.vars = vars;
        this.events = events;
        this.defaultLayoutId = defaultLayoutId;
        this.layouts = Collections.unmodifiableMap(layouts);
        this.slotRules = slotRules;
        this.sourceIds = collectSourceIds(slotRules);
        this.primarySourcesByLayout = resolvePrimarySources(this.layouts, slotRules, options.primarySource());
    }

    public static YamlCodec<ContainerTemplate> codec() { return ContainerTemplateParser.CODEC; }

    /** Decodes a container template from a mapping whose {@code mode} key was already validated by a dispatcher. */
    public static @Nullable ContainerTemplate decodeTrustedMode(YamlNode.Mapping mapping, ConfigDiagnostics diagnostics) {
        return ContainerTemplateParser.parseTrustedMode(
                Objects.requireNonNull(mapping, "mapping"), Objects.requireNonNull(diagnostics, "diagnostics")
        );
    }

    public static ContainerTemplate parse(YamlSection root) {
        return codec().decodeOrThrow(root);
    }

    public static @Nullable ContainerTemplate parse(YamlSection root, ConfigDiagnostics diagnostics) {
        return ContainerTemplateParser.parse(Objects.requireNonNull(root, "root"), Objects.requireNonNull(diagnostics, "diagnostics"));
    }

    @Override public String id() { return id; }
    @Override public String mode() { return MODE; }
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

    Map<String, ViewSourceStore.WindowSpec> activeSourceWindows(MenuLayout layout) {
        Map<String, ViewSourceStore.WindowSpec> out = new LinkedHashMap<>();
        for (char sym : layout.symbols()) {
            SlotRule rule = slotRules.get(sym);
            if (rule != null && rule.sourceId() != null) {
                out.put(rule.sourceId(), new ViewSourceStore.WindowSpec(layout.countOf(sym), rule.scrollStep()));
            }
        }
        return out;
    }

    @Override
    public void collectOpenActions(List<UiAction.OpenView> out) {
        ViewTemplate.collectOpenActions(events.open(), out);
        ViewTemplate.collectOpenActions(events.close(), out);
        for (SlotRule rule : slotRules.values()) {
            for (ActionProgram prog : rule.fallbackActions().flattenPrograms()) {
                ViewTemplate.collectOpenActions(prog, out);
            }
            for (IconBranch b : rule.branches()) {
                for (ActionProgram prog : b.actions().flattenPrograms()) {
                    ViewTemplate.collectOpenActions(prog, out);
                }
            }
        }
    }

    @Nullable ContainerView buildStaticView(
            ViewCatalog.OpenRequest req, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable ViewNavHub navHub
    ) {
        String layout = req.layoutId();
        if (layout != null && !layout.isEmpty() && !hasLayout(layout)) {
            LOGGER.warn("Ignoring open for container '{}': unknown layout '{}'", req.qualifiedId(), layout);
            return null;
        }
        ContainerView b = ContainerView.of(this).catalog(req.catalog()).menuId(req.qualifiedId())
                .frozenArgs(req.args()).permissionChecker(req.permissionChecker()).markPermissionVerified()
                .scheduler(scheduler).placeholders(placeholders).items(items).navHub(navHub);
        if (layout != null && !layout.isEmpty()) b.initialLayoutTrusted(layout);
        return b;
    }

    @Override
    public boolean openStatic(
            ViewCatalog.OpenRequest req, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable ViewNavHub navHub
    ) {
        ContainerView b = buildStaticView(req, scheduler, placeholders, items, navHub);
        return b != null && b.open(req.viewer()) != null;
    }

    private static Set<String> collectSourceIds(Char2ObjectOpenHashMap<SlotRule> rules) {
        Set<String> ids = new LinkedHashSet<>();
        for (SlotRule rule : rules.values()) if (rule.sourceId() != null) ids.add(rule.sourceId());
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

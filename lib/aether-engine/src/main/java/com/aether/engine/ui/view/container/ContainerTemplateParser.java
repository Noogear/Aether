package com.aether.engine.ui.view.container;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.ui.view.internal.ViewActionParser;
import com.aether.engine.ui.view.internal.ViewParseSupport;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewCondition;
import com.aether.engine.ui.view.core.ViewTemplate;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.chars.CharOpenHashSet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private declarative {@link YamlCodec} parser compiling unified container YAML
 * (base {@code display}/{@code actions} with incremental {@code icons} conditional overrides)
 * into canonical {@link ContainerTemplate} instances with cross-field validation.
 */
final class ContainerTemplateParser {

    private static final YamlItemParser.ParseOptions STATIC_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of(), false, true);
    private static final YamlItemParser.ParseOptions SOURCE_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of(), true, true);
    private static final Set<String> ICON_KEYS = Set.of("source", "scroll-step", "display", "actions", "icons");
    private static final Set<String> BRANCH_KEYS = Set.of("condition", "display", "actions");

    private static final YamlCodec<ContainerTemplate.Options> OPTIONS_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("permission", ""),
            YamlCodec.longRange(0L, ViewTemplate.MAX_CLICK_DELAY_MS).optional("min-click-delay", MenuScreen.DEFAULT_CLICK_THROTTLE_MS),
            YamlCodec.STRING.optional("default-layout", ""),
            YamlCodec.BOOL.optional("back-on-esc", false),
            YamlCodec.STRING.optional("primary-source", ""),
            ContainerTemplate.Options::new
    );

    private static final YamlCodec<Map<String, List<String>>> RAW_LAYOUTS_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            YamlCodec.STRING_LIST.map(rows -> Map.of(ViewTemplate.DEFAULT_LAYOUT_ID, rows)),
            YamlCodec.mapOf(YamlCodec.STRING_LIST)
    );

    private static final YamlCodec<ContainerTemplate.Events> EVENTS_CODEC = YamlCodec.record(
            ViewActionParser.ACTION_LIST_CODEC.optional("open", List.of()),
            ViewActionParser.ACTION_LIST_CODEC.optional("close", List.of()),
            ContainerTemplate.Events::new
    );

    private static final YamlCodec<String> MODE_CODEC = YamlCodec.STRING.validate(
            s -> {
                String norm = YamlCodec.normalizeKey(s);
                return "container".equals(norm) || "menu".equals(norm);
            },
            "ContainerTemplate mode must be 'container' (or alias 'menu')"
    );

    private record RawTemplate(
            String id,
            String mode,
            Map<String, CompiledRichText> titles,
            @Nullable MenuKind kind,
            ContainerTemplate.Options options,
            Map<String, CompiledRichText> vars,
            ContainerTemplate.Events events,
            Map<String, List<String>> rawLayouts,
            Map<Character, ContainerTemplate.SlotRule> slotRules
    ) {}

    private static final YamlCodec<RawTemplate> ROOT_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("id", ""),
            MODE_CODEC.optional("mode", ContainerTemplate.MODE),
            ViewParseSupport.TITLES_CODEC.optional("title", Map.of(ViewTemplate.WILDCARD_TITLE_KEY, CompiledRichText.compile(ContainerTemplate.DEFAULT_TITLE))),
            YamlCodec.enumOf(MenuKind.class).optionalNullable("kind"),
            OPTIONS_CODEC.optional("options", ContainerTemplate.Options.DEFAULT),
            YamlCodec.mapOf(ViewParseSupport.PARAM_TEXT).optional("vars", Map.of()),
            EVENTS_CODEC.optional("events", ContainerTemplate.Events.EMPTY),
            RAW_LAYOUTS_CODEC.required("layout"),
            YamlCodec.charMapOf(ContainerTemplateParser::decodeSlotRule).optional("icons", Map.of()),
            RawTemplate::new
    );

    static final YamlCodec<ContainerTemplate> CODEC = (node, diag) -> {
        if (node instanceof YamlNode.Mapping mapping) return parse(mapping.section(), diag);
        diag.error(node.span(), node.path(), "Expected YAML mapping for ContainerTemplate");
        return null;
    };

    private ContainerTemplateParser() {}

    static @Nullable ContainerTemplate parse(YamlSection root, ConfigDiagnostics diag) {
        RawTemplate raw = ROOT_CODEC.decode(root, diag);
        if (raw == null) return null;
        Map<String, MenuLayout> compiledLayouts = compileLayouts(root, raw.kind(), raw.rawLayouts(), diag);
        if (compiledLayouts.isEmpty()) return null;
        String defaultId = raw.options().defaultLayout().isEmpty()
                ? compiledLayouts.keySet().iterator().next() : raw.options().defaultLayout();
        if (!compiledLayouts.containsKey(defaultId)) {
            diag.error(root, "options.default-layout", "Default layout '" + defaultId + "' not found in layout map");
        }
        validateCrossReferences(root, raw, compiledLayouts, diag);
        if (diag.hasErrors()) return null;
        Char2ObjectOpenHashMap<ContainerTemplate.SlotRule> fastRules = new Char2ObjectOpenHashMap<>(raw.slotRules().size());
        for (var entry : raw.slotRules().entrySet()) fastRules.put(entry.getKey().charValue(), entry.getValue());
        return new ContainerTemplate(
                raw.id().strip(), raw.options(), raw.titles(), raw.vars(), raw.events(),
                defaultId, compiledLayouts, fastRules
        );
    }

    private static ContainerTemplate.@Nullable SlotRule decodeSlotRule(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Icon definition must be a YAML mapping with 'display' and/or 'icons'");
            return null;
        }
        int errorsBefore = diag.errorCount();
        diag.warnUnknownKeys(mapping.section(), ICON_KEYS);
        String sourceId = ViewParseSupport.decodeOptNullable(mapping, "source", YamlCodec.NON_BLANK_STRING, diag);
        int scrollStep = ViewParseSupport.decodeOpt(mapping, "scroll-step", YamlCodec.intRange(1, 54), 1, diag);
        if (sourceId == null && mapping.childAdaptive("scroll-step") != null) {
            diag.warn(mapping, "scroll-step", "'scroll-step' has no effect without 'source'");
        }
        YamlNode.Mapping baseDisplay = ViewParseSupport.asOptMap(mapping.childAdaptive("display"), "display", diag);
        ViewAction.Script baseActions = ViewParseSupport.decodeOpt(mapping, "actions", ViewActionParser.SCRIPT_CODEC, ViewAction.Script.EMPTY, diag);
        YamlNode.Seq branchSeq = ViewParseSupport.asOptSeq(mapping.childAdaptive("icons"), "icons", diag);
        if (!ViewParseSupport.requireBaseOrBranches(mapping, baseDisplay, branchSeq,
                "Icon requires 'display' or non-empty 'icons' list", diag)) {
            return null;
        }
        YamlItemParser.ParseOptions itemOpts = sourceId != null ? SOURCE_ITEM_OPTS : STATIC_ITEM_OPTS;
        List<ContainerTemplate.IconBranch> branches = new ArrayList<>();
        boolean closed = ViewParseSupport.collectBranches(
                branchSeq, n -> decodeBranch(n, baseDisplay, itemOpts, diag), ContainerTemplate.IconBranch::condition, branches
        );
        if (baseDisplay != null && !closed) {
            ItemSpec baseSpec = YamlItemParser.parse(baseDisplay.section(), diag, itemOpts);
            if (baseSpec != null) {
                branches.add(new ContainerTemplate.IconBranch(ViewCondition.ALWAYS_TRUE, baseSpec, baseActions, false));
            }
        }
        if (diag.errorCount() > errorsBefore || branches.isEmpty()) return null;
        return ContainerTemplate.SlotRule.ofBranches(sourceId, scrollStep, branches, baseActions);
    }

    private static ContainerTemplate.@Nullable IconBranch decodeBranch(
            YamlNode node, YamlNode.@Nullable Mapping baseDisplay,
            YamlItemParser.ParseOptions itemOpts, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Icon override branch must be a YAML mapping");
            return null;
        }
        int errorsBefore = diag.errorCount();
        diag.warnUnknownKeys(map.section(), BRANCH_KEYS);
        ViewCondition cond = ViewParseSupport.decodeOpt(map, "condition", ViewActionParser.CONDITION_CODEC, ViewCondition.ALWAYS_TRUE, diag);
        YamlNode.Mapping effective = ViewParseSupport.overlayMaps(
                baseDisplay, ViewParseSupport.asOptMap(map.childAdaptive("display"), "display", diag)
        );
        if (effective == null) {
            if (diag.errorCount() == errorsBefore) {
                diag.error(map.span(), map.path(), "Icon branch requires 'display' when parent has no default 'display'");
            }
            return null;
        }
        ItemSpec spec = YamlItemParser.parse(effective.section(), diag, itemOpts);
        boolean explicitActions = map.childAdaptive("actions") != null;
        ViewAction.Script script = explicitActions
                ? ViewParseSupport.decodeOpt(map, "actions", ViewActionParser.SCRIPT_CODEC, ViewAction.Script.EMPTY, diag)
                : ViewAction.Script.EMPTY;
        if (spec == null || diag.errorCount() > errorsBefore) return null;
        return new ContainerTemplate.IconBranch(cond, spec, script, explicitActions);
    }

    private static Map<String, MenuLayout> compileLayouts(
            YamlSection root, @Nullable MenuKind explicitKind, Map<String, List<String>> rawLayouts, ConfigDiagnostics diag
    ) {
        if (rawLayouts.isEmpty()) {
            diag.error(root, "layout", "ContainerTemplate requires a non-empty 'layout' list or named tab map");
            return Map.of();
        }
        Map<String, MenuLayout> out = new LinkedHashMap<>(rawLayouts.size());
        MenuKind uniformKind = explicitKind;
        for (var entry : rawLayouts.entrySet()) {
            String tabId = entry.getKey();
            List<String> rows = entry.getValue();
            if (rows.isEmpty()) {
                diag.error(root, "layout." + tabId, "Empty layout rows for tab '" + tabId + "'");
                continue;
            }
            MenuLayout compiled = compileGrid(root, tabId, uniformKind, rows, diag);
            if (compiled == null) continue;
            if (uniformKind == null) uniformKind = compiled.kind();
            else if (compiled.kind() != uniformKind) {
                diag.error(root, "layout." + tabId, "Tab '" + tabId + "' kind " + compiled.kind() + " mismatches " + uniformKind);
                continue;
            }
            out.put(tabId, compiled);
        }
        return out;
    }

    private static @Nullable MenuLayout compileGrid(
            YamlSection root, String tabId, @Nullable MenuKind kind, List<String> rows, ConfigDiagnostics diag
    ) {
        try {
            String[] arr = rows.toArray(String[]::new);
            return kind != null ? MenuLayout.of(kind, arr) : MenuLayout.of(arr);
        } catch (IllegalArgumentException ex) {
            diag.error(root, "layout." + tabId, ex.getMessage() != null ? ex.getMessage() : "Invalid layout");
            return null;
        }
    }

    private static void validateCrossReferences(
            YamlSection root, RawTemplate raw, Map<String, MenuLayout> layouts, ConfigDiagnostics diag
    ) {
        CharOpenHashSet allSymbols = new CharOpenHashSet();
        for (MenuLayout layout : layouts.values()) for (char ch : layout.symbols()) allSymbols.add(ch);
        if (!raw.options().primarySource().isEmpty() && !hasDeclaredSource(raw.slotRules(), raw.options().primarySource())) {
            diag.error(root, "options.primary-source", "Unknown primary-source '" + raw.options().primarySource() + "'");
        }
        SourceSpan rootSpan = root.spanOf("");
        validateActions(raw.events().open(), layouts, allSymbols, false, rootSpan, "events.open", diag);
        validateActions(raw.events().close(), layouts, allSymbols, false, rootSpan, "events.close", diag);
        for (var entry : raw.slotRules().entrySet()) {
            char sym = entry.getKey();
            String base = "icons." + sym;
            if (!allSymbols.contains(sym)) diag.warn(root, base, "Icon symbol '" + sym + "' is not referenced by any layout");
            ContainerTemplate.SlotRule rule = entry.getValue();
            validateActions(rule.fallbackActions().flattenAllActions(), layouts, allSymbols, true, rootSpan, base, diag);
            for (ContainerTemplate.IconBranch b : rule.branches()) {
                validateActions(b.actions().flattenAllActions(), layouts, allSymbols, true, rootSpan, base, diag);
            }
        }
    }

    private static void validateActions(
            List<ViewAction> actions, Map<String, MenuLayout> layouts, CharOpenHashSet allSymbols,
            boolean allowArm, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        for (int i = 0, n = actions.size(); i < n; i++) {
            ViewAction action = actions.get(i);
            if (action instanceof ViewAction.Arm && !allowArm) {
                diag.error(span, path, "Action 'arm' is only valid inside slot click actions");
            } else if (action instanceof ViewAction.SwitchLayout sw && sw.layoutId().isStatic() && !layouts.containsKey(sw.layoutId().raw())) {
                diag.error(span, path, "layout action targets unknown tab '" + sw.layoutId().raw() + "'");
            } else if (action instanceof ViewAction.Refresh ref && !ref.isFull()) {
                for (char sym : ref.symbols()) {
                    if (!allSymbols.contains(sym)) diag.error(span, path, "refresh targets unknown symbol '" + sym + "'");
                }
            } else if (action instanceof ViewAction.Branch b) {
                validateActions(b.actions(), layouts, allSymbols, allowArm, span, path, diag);
                validateActions(b.deny(), layouts, allSymbols, allowArm, span, path, diag);
            }
        }
    }

    private static boolean hasDeclaredSource(Map<Character, ContainerTemplate.SlotRule> rules, String sourceId) {
        for (ContainerTemplate.SlotRule rule : rules.values()) if (sourceId.equals(rule.sourceId())) return true;
        return false;
    }
}

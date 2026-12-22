package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.chars.CharOpenHashSet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private declarative {@link YamlCodec} parser compiling unified Chest menu YAML
 * (base {@code display}/{@code actions} with incremental {@code icons} conditional overrides)
 * into canonical {@link MenuTemplate} instances with cross-field validation.
 */
final class MenuTemplateParser {

    private static final YamlItemParser.ParseOptions STATIC_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of(), false, true);
    private static final YamlItemParser.ParseOptions SOURCE_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of(), true, true);
    private static final Set<String> ICON_KEYS = Set.of("source", "display", "actions", "icons");
    private static final Set<String> BRANCH_KEYS = Set.of("condition", "display", "actions");

    private static final YamlCodec<MenuTemplate.Options> OPTIONS_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("permission", ""),
            YamlCodec.longRange(0L, MenuTemplate.MAX_CLICK_DELAY_MS).optional("min-click-delay", MenuScreen.DEFAULT_CLICK_THROTTLE_MS),
            YamlCodec.STRING.optional("default-layout", ""),
            YamlCodec.BOOL.optional("back-on-esc", false),
            YamlCodec.STRING.optional("primary-source", ""),
            MenuTemplate.Options::new
    );

    private static final YamlCodec<Map<String, List<String>>> RAW_LAYOUTS_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            YamlCodec.STRING_LIST.map(rows -> Map.of(MenuTemplate.DEFAULT_LAYOUT_ID, rows)),
            YamlCodec.mapOf(YamlCodec.STRING_LIST)
    );

    private static final YamlCodec<MenuTemplate.Events> EVENTS_CODEC = YamlCodec.record(
            MenuActionParser.ACTION_LIST_CODEC.optional("open", List.of()),
            MenuActionParser.ACTION_LIST_CODEC.optional("close", List.of()),
            MenuTemplate.Events::new
    );

    private static final YamlCodec<String> CHEST_MODE_CODEC = YamlCodec.STRING.validate(
            s -> "chest".equals(YamlCodec.normalizeKey(s)),
            "MenuTemplate mode must be 'chest'"
    );

    private record RawTemplate(
            String id,
            String mode,
            Map<String, CompiledRichText> titles,
            @Nullable MenuKind kind,
            MenuTemplate.Options options,
            Map<String, CompiledRichText> vars,
            MenuTemplate.Events events,
            Map<String, List<String>> rawLayouts,
            Map<Character, MenuTemplate.SlotRule> slotRules
    ) {}

    private static final YamlCodec<RawTemplate> ROOT_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("id", ""),
            CHEST_MODE_CODEC.optional("mode", "chest"),
            ViewParseSupport.TITLES_CODEC.optional("title", Map.of(MenuTemplate.WILDCARD_TITLE_KEY, CompiledRichText.compile(MenuTemplate.DEFAULT_TITLE))),
            YamlCodec.enumOf(MenuKind.class).optionalNullable("kind"),
            OPTIONS_CODEC.optional("options", MenuTemplate.Options.DEFAULT),
            YamlCodec.mapOf(ViewParseSupport.PARAM_TEXT).optional("vars", Map.of()),
            EVENTS_CODEC.optional("events", MenuTemplate.Events.EMPTY),
            RAW_LAYOUTS_CODEC.required("layout"),
            YamlCodec.charMapOf(MenuTemplateParser::decodeSlotRule).optional("icons", Map.of()),
            RawTemplate::new
    );

    static final YamlCodec<MenuTemplate> CODEC = (node, diag) -> {
        if (node instanceof YamlNode.Mapping mapping) return parse(mapping.section(), diag);
        diag.error(node.span(), node.path(), "Expected YAML mapping for MenuTemplate");
        return null;
    };

    private MenuTemplateParser() {}

    static @Nullable MenuTemplate parse(YamlSection root, ConfigDiagnostics diag) {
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
        Char2ObjectOpenHashMap<MenuTemplate.SlotRule> fastRules = new Char2ObjectOpenHashMap<>(raw.slotRules().size());
        for (var entry : raw.slotRules().entrySet()) fastRules.put(entry.getKey().charValue(), entry.getValue());
        return new MenuTemplate(
                raw.id().strip(), raw.options(), raw.titles(), raw.vars(), raw.events(),
                defaultId, compiledLayouts, fastRules
        );
    }

    private static MenuTemplate.@Nullable SlotRule decodeSlotRule(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Icon definition must be a YAML mapping with 'display' and/or 'icons'");
            return null;
        }
        int errorsBefore = diag.errorCount();
        diag.warnUnknownKeys(mapping.section(), ICON_KEYS);
        String sourceId = ViewParseSupport.decodeOptNullable(mapping, "source", YamlCodec.NON_BLANK_STRING, diag);
        YamlNode.Mapping baseDisplay = ViewParseSupport.asOptMap(mapping.childAdaptive("display"), "display", diag);
        MenuAction.Script baseActions = ViewParseSupport.decodeOpt(mapping, "actions", MenuActionParser.SCRIPT_CODEC, MenuAction.Script.EMPTY, diag);
        YamlNode.Seq branchSeq = ViewParseSupport.asOptSeq(mapping.childAdaptive("icons"), "icons", diag);
        if (!ViewParseSupport.requireBaseOrBranches(mapping, baseDisplay, branchSeq,
                "Icon requires 'display' or non-empty 'icons' list", diag)) {
            return null;
        }
        YamlItemParser.ParseOptions itemOpts = sourceId != null ? SOURCE_ITEM_OPTS : STATIC_ITEM_OPTS;
        List<MenuTemplate.IconBranch> branches = new ArrayList<>();
        boolean closed = ViewParseSupport.collectBranches(
                branchSeq, n -> decodeBranch(n, baseDisplay, itemOpts, diag), MenuTemplate.IconBranch::condition, branches
        );
        if (baseDisplay != null && !closed) {
            ItemSpec baseSpec = YamlItemParser.parse(baseDisplay.section(), diag, itemOpts);
            if (baseSpec != null) {
                branches.add(new MenuTemplate.IconBranch(MenuCondition.ALWAYS_TRUE, baseSpec, baseActions, false));
            }
        }
        if (diag.errorCount() > errorsBefore || branches.isEmpty()) return null;
        return MenuTemplate.SlotRule.ofBranches(sourceId, branches, baseActions);
    }

    private static MenuTemplate.@Nullable IconBranch decodeBranch(
            YamlNode node, YamlNode.@Nullable Mapping baseDisplay,
            YamlItemParser.ParseOptions itemOpts, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Icon override branch must be a YAML mapping");
            return null;
        }
        int errorsBefore = diag.errorCount();
        diag.warnUnknownKeys(map.section(), BRANCH_KEYS);
        MenuCondition cond = ViewParseSupport.decodeOpt(map, "condition", MenuActionParser.CONDITION_CODEC, MenuCondition.ALWAYS_TRUE, diag);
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
        MenuAction.Script script = explicitActions
                ? ViewParseSupport.decodeOpt(map, "actions", MenuActionParser.SCRIPT_CODEC, MenuAction.Script.EMPTY, diag)
                : MenuAction.Script.EMPTY;
        if (spec == null || diag.errorCount() > errorsBefore) return null;
        return new MenuTemplate.IconBranch(cond, spec, script, explicitActions);
    }

    private static Map<String, MenuLayout> compileLayouts(
            YamlSection root, @Nullable MenuKind explicitKind, Map<String, List<String>> rawLayouts, ConfigDiagnostics diag
    ) {
        if (rawLayouts.isEmpty()) {
            diag.error(root, "layout", "MenuTemplate requires a non-empty 'layout' list or named tab map");
            return Map.of();
        }
        Map<String, MenuLayout> out = new LinkedHashMap<>(rawLayouts.size());
        MenuKind uniformKind = explicitKind;
        for (var entry : rawLayouts.entrySet()) {
            String tabId = entry.getKey();
            List<String> rows = entry.getValue();
            if (rows.isEmpty()) { diag.error(root, "layout." + tabId, "Empty layout rows for tab '" + tabId + "'"); continue; }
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
            MenuTemplate.SlotRule rule = entry.getValue();
            validateActions(rule.fallbackActions().flattenAllActions(), layouts, allSymbols, true, rootSpan, base, diag);
            for (MenuTemplate.IconBranch b : rule.branches()) {
                validateActions(b.actions().flattenAllActions(), layouts, allSymbols, true, rootSpan, base, diag);
            }
        }
    }

    private static void validateActions(
            List<MenuAction> actions, Map<String, MenuLayout> layouts, CharOpenHashSet allSymbols,
            boolean allowArm, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        for (int i = 0, n = actions.size(); i < n; i++) {
            MenuAction action = actions.get(i);
            if (action instanceof MenuAction.Arm && !allowArm) {
                diag.error(span, path, "Action 'arm' is only valid inside slot click actions");
            } else if (action instanceof MenuAction.SwitchLayout sw && sw.layoutId().isStatic() && !layouts.containsKey(sw.layoutId().raw())) {
                diag.error(span, path, "layout action targets unknown tab '" + sw.layoutId().raw() + "'");
            } else if (action instanceof MenuAction.Refresh ref && !ref.isFull()) {
                for (char sym : ref.symbols()) {
                    if (!allSymbols.contains(sym)) diag.error(span, path, "refresh targets unknown symbol '" + sym + "'");
                }
            } else if (action instanceof MenuAction.Branch b) {
                validateActions(b.actions(), layouts, allSymbols, allowArm, span, path, diag);
                validateActions(b.deny(), layouts, allSymbols, allowArm, span, path, diag);
            }
        }
    }

    private static boolean hasDeclaredSource(Map<Character, MenuTemplate.SlotRule> rules, String sourceId) {
        for (MenuTemplate.SlotRule rule : rules.values()) if (sourceId.equals(rule.sourceId())) return true;
        return false;
    }
}

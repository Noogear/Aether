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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private declarative {@link YamlCodec} parser compiling menu YAML into canonical
 * {@link MenuTemplate} instances with cross-field validation.
 */
final class MenuTemplateParser {

    private static final YamlItemParser.ParseOptions STATIC_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of("actions"), false, true);
    private static final YamlItemParser.ParseOptions BRANCH_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of(), false, true);
    private static final YamlItemParser.ParseOptions SOURCE_ITEM_OPTS =
            new YamlItemParser.ParseOptions(null, Set.of(), true, true);

    private static final YamlCodec<CompiledRichText> PARAM_TEXT = YamlCodec.STRING.map(CompiledRichText::compile);

    private static final YamlCodec<MenuTemplate.Options> OPTIONS_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("permission", ""),
            YamlCodec.longRange(0L, MenuTemplate.MAX_CLICK_DELAY_MS).optional("min-click-delay", MenuScreen.DEFAULT_CLICK_THROTTLE_MS),
            YamlCodec.STRING.optional("default-layout", ""),
            YamlCodec.BOOL.optional("back-on-esc", false),
            YamlCodec.STRING.optional("primary-source", ""),
            MenuTemplate.Options::new
    );

    private static final YamlCodec<Map<String, CompiledRichText>> TITLES_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Scalar,
            PARAM_TEXT.map(single -> Map.of(MenuTemplate.WILDCARD_TITLE_KEY, single)),
            YamlCodec.mapOf(PARAM_TEXT)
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

    private static final YamlCodec<MenuTemplate.IconBranch> STATIC_BRANCH_CODEC = branchCodec(BRANCH_ITEM_OPTS);
    private static final YamlCodec<MenuTemplate.IconBranch> SOURCE_BRANCH_CODEC = branchCodec(SOURCE_ITEM_OPTS);

    private static final YamlCodec<MenuTemplate.SlotRule> SOURCE_SLOT_CODEC = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.required("source"),
            YamlCodec.listOf(SOURCE_BRANCH_CODEC).required("icons"),
            MenuActionParser.SCRIPT_CODEC.optional("actions", MenuAction.Script.EMPTY),
            MenuTemplate.SlotRule::ofBranches
    );

    private static final YamlCodec<MenuTemplate.SlotRule> SLOT_RULE_CODEC = (node, diag) -> switch (node) {
        case YamlNode.Seq seq -> {
            List<MenuTemplate.IconBranch> branches = YamlCodec.listOf(STATIC_BRANCH_CODEC).decode(seq, diag);
            yield branches == null ? null : MenuTemplate.SlotRule.ofBranches(null, branches, MenuAction.Script.EMPTY);
        }
        case YamlNode.Mapping m when m.contains("source") -> SOURCE_SLOT_CODEC.decode(m, diag);
        case YamlNode.Mapping m -> decodeStaticIcon(m, diag);
        case YamlNode.Scalar s -> {
            diag.error(s.span(), s.path(), "Icon definition must be a mapping or branch list");
            yield null;
        }
    };

    private record RawTemplate(
            String id,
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
            TITLES_CODEC.optional("title", Map.of(MenuTemplate.WILDCARD_TITLE_KEY, CompiledRichText.compile(MenuTemplate.DEFAULT_TITLE))),
            YamlCodec.enumOf(MenuKind.class).optionalNullable("kind"),
            OPTIONS_CODEC.optional("options", MenuTemplate.Options.DEFAULT),
            YamlCodec.mapOf(PARAM_TEXT).optional("vars", Map.of()),
            EVENTS_CODEC.optional("events", MenuTemplate.Events.EMPTY),
            RAW_LAYOUTS_CODEC.required("layout"),
            YamlCodec.charMapOf(SLOT_RULE_CODEC).optional("icons", Map.of()),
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

    private static MenuTemplate.@Nullable SlotRule decodeStaticIcon(YamlNode.Mapping m, ConfigDiagnostics diag) {
        ItemSpec spec = YamlItemParser.parse(m.section(), diag, STATIC_ITEM_OPTS);
        YamlNode actionsNode = m.child("actions");
        MenuAction.Script script = actionsNode != null
                ? MenuActionParser.SCRIPT_CODEC.decode(actionsNode, diag) : MenuAction.Script.EMPTY;
        if (spec == null || script == null) return null;
        return MenuTemplate.SlotRule.ofStatic(spec, script);
    }

    private static YamlCodec<MenuTemplate.IconBranch> branchCodec(YamlItemParser.ParseOptions opts) {
        return YamlCodec.record(
                MenuActionParser.CONDITION_CODEC.optional("condition", MenuCondition.ALWAYS_TRUE),
                YamlItemParser.codec(opts).required("display"),
                MenuActionParser.SCRIPT_CODEC.optional("actions", MenuAction.Script.EMPTY),
                MenuTemplate.IconBranch::new
        );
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
            if (!allSymbols.contains(sym)) {
                diag.warn(root, base, "Icon symbol '" + sym + "' is not referenced by any layout");
            }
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

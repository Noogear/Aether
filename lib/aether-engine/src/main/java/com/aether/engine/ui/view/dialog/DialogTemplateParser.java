package com.aether.engine.ui.view.dialog;

import com.aether.engine.ui.view.internal.ViewActionParser;
import com.aether.engine.ui.view.internal.ViewParseSupport;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewTemplate;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRule;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonBranch;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonRule;
import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.InputRule;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import com.aether.engine.ui.view.dialog.DialogTemplate.AfterAction;
import com.aether.engine.ui.view.dialog.DialogTemplate.Events;
import com.aether.engine.ui.view.dialog.DialogTemplate.Kind;
import com.aether.engine.ui.view.dialog.DialogTemplate.Options;
import com.aether.engine.ui.view.dialog.DialogTemplate.Page;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.aether.engine.ui.view.internal.ViewParseSupport.decodeOpt;

/**
 * Package-private declarative {@link YamlCodec} parser compiling Dialog root configuration,
 * multi-layout pages, native type inference, and cross-reference validation into {@link DialogTemplate}.
 */
final class DialogTemplateParser {

    private static final Set<String> ROOT_KEYS = Set.of(
            "id", "mode", "type", "title", "external-title", "can-close-with-escape", "pause",
            "after-action", "columns", "button-width", "options", "vars", "events", "layouts",
            "body", "inputs", "buttons", "yes", "no", "action", "exit-action", "dialogs"
    );
    private static final Set<String> PAGE_KEYS = Set.of(
            "type", "can-close-with-escape", "pause", "after-action", "columns", "button-width",
            "body", "inputs", "buttons", "yes", "no", "action", "exit-action", "dialogs"
    );

    private static final YamlCodec<Options> OPTIONS_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("permission", ""),
            YamlCodec.longRange(0L, ViewTemplate.MAX_CLICK_DELAY_MS).optional("min-click-delay", DialogTemplate.DEFAULT_CLICK_DELAY_MS),
            YamlCodec.STRING.optional("default-layout", ""),
            YamlCodec.BOOL.optional("back-on-esc", false),
            YamlCodec.STRING.optional("primary-source", ""),
            YamlCodec.STRING.optional("fallback-menu", ""),
            DialogActionCodec.DURATION_SECONDS_CODEC.optional("lifetime", DialogTemplate.DEFAULT_LIFETIME_SECONDS),
            YamlCodec.BOOL.optional("seamless", true),
            Options::new
    );

    private static final YamlCodec<Events> EVENTS_CODEC = YamlCodec.record(
            ViewActionParser.ACTION_LIST_CODEC.optional("open", List.of()),
            ViewActionParser.ACTION_LIST_CODEC.optional("close", List.of()),
            ViewActionParser.ACTION_LIST_CODEC.optional("cancel", List.of()),
            Events::new
    );

    private record PageDefaults(
            Kind kind, boolean canCloseWithEscape, boolean pause, AfterAction afterAction, int columns, int buttonWidth
    ) {}

    static final YamlCodec<DialogTemplate> CODEC = (node, diag) -> {
        if (node instanceof YamlNode.Mapping mapping) return parse(mapping.section(), diag);
        diag.error(node.span(), node.path(), "Expected YAML mapping for DialogTemplate");
        return null;
    };

    private DialogTemplateParser() {}

    static @Nullable DialogTemplate parse(YamlSection root, ConfigDiagnostics diag) {
        YamlNode.Mapping map = root.asNode();
        int errorsBefore = diag.errorCount();
        diag.warnUnknownKeys(root, ROOT_KEYS);
        validateMode(map, diag);
        String id = decodeOpt(map, "id", YamlCodec.STRING, "", diag).strip();
        Map<String, CompiledRichText> titles = decodeOpt(map, "title", ViewParseSupport.TITLES_CODEC,
                Map.of(DialogTemplate.WILDCARD_TITLE_KEY, CompiledRichText.compile(DialogTemplate.DEFAULT_TITLE)), diag);
        Map<String, CompiledRichText> extTitles = decodeOpt(map, "external-title", ViewParseSupport.TITLES_CODEC, Map.of(), diag);
        Options options = decodeOpt(map, "options", OPTIONS_CODEC, Options.DEFAULT, diag);
        Map<String, CompiledRichText> vars = decodeOpt(map, "vars", YamlCodec.mapOf(ViewParseSupport.PARAM_TEXT), Map.of(), diag);
        Events events = decodeOpt(map, "events", EVENTS_CODEC, Events.EMPTY, diag);
        PageDefaults defaults = decodePageDefaults(map, new PageDefaults(
                Kind.AUTO, true, false, AfterAction.CLOSE, DialogTemplate.DEFAULT_COLUMNS, DialogTemplate.DEFAULT_BUTTON_WIDTH
        ), diag);
        Map<String, Page> layouts = decodeLayouts(map, defaults, diag);
        if (layouts.isEmpty()) return null;
        String defaultId = options.defaultLayout().isEmpty() ? layouts.keySet().iterator().next() : options.defaultLayout();
        if (!layouts.containsKey(defaultId)) {
            diag.error(root, "options.default-layout", "Default layout '" + defaultId + "' not found in layouts");
        }
        validateCrossRefs(root, options, events, layouts, diag);
        if (diag.errorCount() > errorsBefore) return null;
        return new DialogTemplate(id, options, titles, extTitles, vars, events, defaultId, layouts);
    }

    private static void validateMode(YamlNode.Mapping map, ConfigDiagnostics diag) {
        YamlNode modeNode = map.childAdaptive("mode");
        if (modeNode == null) return;
        String raw = YamlCodec.STRING.decode(modeNode, diag);
        if (raw != null && !"dialog".equals(YamlCodec.normalizeKey(raw))) {
            diag.error(modeNode.span(), modeNode.path(), "DialogTemplate mode must be 'dialog'");
        }
    }

    private static PageDefaults decodePageDefaults(YamlNode.Mapping map, PageDefaults fallback, ConfigDiagnostics diag) {
        Kind kind = decodeOpt(map, "type", YamlCodec.enumOf(Kind.class), fallback.kind(), diag);
        boolean esc = decodeOpt(map, "can-close-with-escape", YamlCodec.BOOL, fallback.canCloseWithEscape(), diag);
        boolean pause = decodeOpt(map, "pause", YamlCodec.BOOL, fallback.pause(), diag);
        AfterAction after = decodeOpt(map, "after-action", YamlCodec.enumOf(AfterAction.class), fallback.afterAction(), diag);
        int cols = decodeOpt(map, "columns", YamlCodec.intRange(1, 16), fallback.columns(), diag);
        int width = decodeOpt(map, "button-width", YamlCodec.intRange(1, 1024), fallback.buttonWidth(), diag);
        if (pause && after == AfterAction.NONE) {
            diag.error(map.span(), map.path(), "Dialogs with pause=true cannot use after_action=none");
        }
        return new PageDefaults(kind, esc, pause, after, cols, width);
    }

    private static Map<String, Page> decodeLayouts(YamlNode.Mapping root, PageDefaults defaults, ConfigDiagnostics diag) {
        YamlNode layoutsNode = root.childAdaptive("layouts");
        Map<String, Page> out = new LinkedHashMap<>();
        if (layoutsNode == null) {
            Page page = decodePage(root, defaults, diag);
            if (page != null) out.put(DialogTemplate.DEFAULT_LAYOUT_ID, page);
            return out;
        }
        if (!(layoutsNode instanceof YamlNode.Mapping layoutsMap) || layoutsMap.isEmpty()) {
            diag.error(layoutsNode.span(), layoutsNode.path(), "Dialog 'layouts' must be a non-empty YAML mapping");
            return out;
        }
        for (var entry : layoutsMap.entries().entrySet()) {
            if (!(entry.getValue() instanceof YamlNode.Mapping pageMap)) {
                diag.error(entry.getValue().span(), entry.getValue().path(), "Dialog layout must be a YAML mapping");
                continue;
            }
            diag.warnUnknownKeys(pageMap.section(), PAGE_KEYS);
            Page page = decodePage(pageMap, decodePageDefaults(pageMap, defaults, diag), diag);
            if (page != null) out.put(entry.getKey(), page);
        }
        return out;
    }

    private static @Nullable Page decodePage(YamlNode.Mapping map, PageDefaults defs, ConfigDiagnostics diag) {
        List<BodyRule> bodies = DialogRuleParser.decodeBodies(map.childAdaptive("body"), diag);
        List<InputRule> inputs = DialogRuleParser.decodeInputs(map.childAdaptive("inputs"), diag);
        List<ButtonRule> buttons = DialogRuleParser.decodeButtonsMap(map.childAdaptive("buttons"), diag);
        ButtonRule yes = DialogRuleParser.decodeSingleButton("yes", map.childAdaptive("yes"), diag);
        ButtonRule no = DialogRuleParser.decodeSingleButton("no", map.childAdaptive("no"), diag);
        ButtonRule action = DialogRuleParser.decodeSingleButton("action", map.childAdaptive("action"), diag);
        ButtonRule exit = DialogRuleParser.decodeSingleButton("exit-action", map.childAdaptive("exit-action"), diag);
        List<DialogRef> dialogs = decodeOpt(map, "dialogs", YamlCodec.listOf(DialogActionCodec.DIALOG_REF_CODEC), List.of(), diag);
        Kind resolved = resolveKind(defs.kind(), buttons, yes, no, dialogs);
        if (!validatePageKind(resolved, buttons, yes, no, dialogs, map.span(), map.path(), diag)) return null;
        return new Page(resolved, defs.canCloseWithEscape(), defs.pause(), defs.afterAction(),
                defs.columns(), defs.buttonWidth(), bodies, inputs, buttons, yes, no, action, exit, dialogs);
    }

    private static Kind resolveKind(
            Kind declared, List<ButtonRule> buttons, @Nullable ButtonRule yes,
            @Nullable ButtonRule no, List<DialogRef> dialogs
    ) {
        if (declared != Kind.AUTO) return declared;
        if (!dialogs.isEmpty()) return Kind.DIALOG_LIST;
        if (yes != null || no != null) return Kind.CONFIRMATION;
        return buttons.isEmpty() ? Kind.NOTICE : Kind.MULTI_ACTION;
    }

    private static boolean validatePageKind(
            Kind kind, List<ButtonRule> buttons, @Nullable ButtonRule yes, @Nullable ButtonRule no,
            List<DialogRef> dialogs, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (kind == Kind.CONFIRMATION && (yes == null || no == null)) {
            diag.error(span, path, "Confirmation dialog requires both 'yes' and 'no' buttons");
            return false;
        }
        if (kind == Kind.MULTI_ACTION && buttons.isEmpty()) {
            diag.error(span, path, "Multi-action dialog requires at least one button under 'buttons'");
            return false;
        }
        if (kind == Kind.DIALOG_LIST && dialogs.isEmpty()) {
            diag.error(span, path, "Dialog-list requires at least one entry under 'dialogs'");
            return false;
        }
        return true;
    }

    private static void validateCrossRefs(
            YamlSection root, Options options, Events events, Map<String, Page> layouts, ConfigDiagnostics diag
    ) {
        Set<String> allSources = new HashSet<>();
        for (Page p : layouts.values()) allSources.addAll(p.activeSourceWindows().keySet());
        if (!options.primarySource().isEmpty() && !allSources.contains(options.primarySource())) {
            diag.error(root, "options.primary-source", "Unknown primary-source '" + options.primarySource() + "'");
        }
        SourceSpan span = root.spanOf("");
        validateActionList(events.open(), layouts, span, "events.open", diag);
        validateActionList(events.close(), layouts, span, "events.close", diag);
        validateActionList(events.cancel(), layouts, span, "events.cancel", diag);
        for (var e : layouts.entrySet()) {
            validatePageButtons(e.getValue(), layouts, span, "layouts." + e.getKey(), diag);
        }
    }

    private static void validatePageButtons(
            Page p, Map<String, Page> layouts, SourceSpan span, String base, ConfigDiagnostics diag
    ) {
        for (ButtonRule b : p.buttons()) validateButtonActions(b, layouts, span, base + ".buttons." + b.id(), diag);
        if (p.yes() != null) validateButtonActions(p.yes(), layouts, span, base + ".yes", diag);
        if (p.no() != null) validateButtonActions(p.no(), layouts, span, base + ".no", diag);
        if (p.action() != null) validateButtonActions(p.action(), layouts, span, base + ".action", diag);
        if (p.exitAction() != null) validateButtonActions(p.exitAction(), layouts, span, base + ".exit-action", diag);
    }

    private static void validateButtonActions(
            ButtonRule rule, Map<String, Page> layouts, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (rule.fallbackAction() instanceof ServerActions sa) validateActionList(sa.actions(), layouts, span, path, diag);
        for (ButtonBranch b : rule.branches()) {
            if (b.action() instanceof ServerActions sa) validateActionList(sa.actions(), layouts, span, path, diag);
        }
    }

    private static void validateActionList(
            List<ViewAction> actions, Map<String, Page> layouts, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        for (int i = 0, n = actions.size(); i < n; i++) {
            ViewAction act = actions.get(i);
            if (act instanceof ViewAction.Arm) {
                diag.error(span, path, "Action 'arm' is only supported in container views");
            } else if (act instanceof ViewAction.SwitchLayout sw && sw.layoutId().isStatic()
                    && !layouts.containsKey(sw.layoutId().raw())) {
                diag.error(span, path, "layout action targets unknown dialog layout '" + sw.layoutId().raw() + "'");
            } else if (act instanceof ViewAction.Branch b) {
                validateActionList(b.actions(), layouts, span, path, diag);
                validateActionList(b.deny(), layouts, span, path, diag);
            }
        }
    }
}

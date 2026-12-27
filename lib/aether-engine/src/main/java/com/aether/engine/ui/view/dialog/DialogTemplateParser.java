package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.CompiledText;
import com.aether.engine.ui.view.internal.UiActionParser;
import com.aether.engine.ui.view.internal.ViewParseSupport;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewTemplate;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.dialog.DialogElements.BodyBranch;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRule;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonBranch;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonRule;
import com.aether.engine.ui.view.dialog.DialogElements.CustomBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.InputRule;
import com.aether.engine.ui.view.dialog.DialogElements.NativeAction;
import com.aether.engine.ui.view.dialog.DialogElements.NativeActionKind;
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

/**
 * Package-private declarative {@link YamlCodec} parser compiling Dialog root configuration,
 * multi-layout pages, native type inference, and cross-reference validation into {@link DialogTemplate}.
 */
final class DialogTemplateParser {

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
            UiActionParser.ACTION_PROGRAM_CODEC.optional("open", ActionProgram.EMPTY),
            UiActionParser.ACTION_PROGRAM_CODEC.optional("close", ActionProgram.EMPTY),
            UiActionParser.ACTION_PROGRAM_CODEC.optional("cancel", ActionProgram.EMPTY),
            Events::new
    );

    private record PageDefaults(
            Kind kind, boolean canCloseWithEscape, boolean pause, AfterAction afterAction, int columns, int buttonWidth
    ) {}

    static final YamlCodec<DialogTemplate> CODEC = YamlCodec.mapping(
            "Expected YAML mapping for DialogTemplate", r -> parse(r, true)
    );

    private DialogTemplateParser() {}

    static @Nullable DialogTemplate parse(YamlSection root, ConfigDiagnostics diag) {
        return root.asNode().read(diag, r -> parse(r, true));
    }

    static @Nullable DialogTemplate parseTrustedMode(YamlNode.Mapping mapping, ConfigDiagnostics diag) {
        return mapping.read(diag, r -> parse(r, false));
    }

    private static @Nullable DialogTemplate parse(YamlFieldReader r, boolean validateMode) {
        ConfigDiagnostics diag = r.diagnostics();
        YamlSection root = r.mapping().section();
        if (validateMode) validateMode(r, diag);
        else r.allow("mode");
        String id = r.opt("id", YamlCodec.STRING, "").strip();
        Map<String, CompiledRichText> titles = r.opt("title", ViewParseSupport.TITLES_CODEC,
                Map.of(DialogTemplate.WILDCARD_TITLE_KEY, CompiledRichText.compile(DialogTemplate.DEFAULT_TITLE)));
        Map<String, CompiledRichText> extTitles = r.opt("external-title", ViewParseSupport.TITLES_CODEC, Map.of());
        Options options = r.opt("options", OPTIONS_CODEC, Options.DEFAULT);
        Map<String, CompiledRichText> vars = r.opt("vars", YamlCodec.mapOf(ViewParseSupport.PARAM_TEXT), Map.of());
        Events events = r.opt("events", EVENTS_CODEC, Events.EMPTY);
        PageDefaults defaults = decodePageDefaults(r, new PageDefaults(
                Kind.AUTO, true, false, AfterAction.CLOSE, DialogTemplate.DEFAULT_COLUMNS, DialogTemplate.DEFAULT_BUTTON_WIDTH
        ), diag);
        Map<String, Page> layouts = decodeLayouts(r, defaults, diag);
        if (layouts.isEmpty()) return null;
        String defaultId = options.defaultLayout().isEmpty() ? layouts.keySet().iterator().next() : options.defaultLayout();
        if (!layouts.containsKey(defaultId)) {
            diag.error(root, "options.default-layout", "Default layout '" + defaultId + "' not found in layouts");
        }
        if (titles.isEmpty()) {
            diag.error(root, "title", "Title map must not be empty");
        } else if (!titles.containsKey(DialogTemplate.WILDCARD_TITLE_KEY) && !titles.containsKey(defaultId)) {
            diag.error(root, "title", "Title map must contain '*' or default layout '" + defaultId + "'");
        }
        validateCrossRefs(root, options, events, layouts, diag);
        if (r.hasErrors()) return null;
        return new DialogTemplate(id, options, titles, extTitles, vars, events, defaultId, layouts);
    }

    private static void validateMode(YamlFieldReader r, ConfigDiagnostics diag) {
        YamlNode modeNode = r.node("mode");
        if (modeNode == null) return;
        String raw = YamlCodec.STRING.decode(modeNode, diag);
        if (raw != null && !"dialog".equals(YamlCodec.normalizeKey(raw))) {
            diag.error(modeNode.span(), modeNode.path(), "DialogTemplate mode must be 'dialog'");
        }
    }

    private static PageDefaults decodePageDefaults(YamlFieldReader r, PageDefaults fallback, ConfigDiagnostics diag) {
        Kind kind = r.opt("type", YamlCodec.enumOf(Kind.class), fallback.kind());
        boolean esc = r.opt("can-close-with-escape", YamlCodec.BOOL, fallback.canCloseWithEscape());
        boolean pause = r.opt("pause", YamlCodec.BOOL, fallback.pause());
        AfterAction after = r.opt("after-action", YamlCodec.enumOf(AfterAction.class), fallback.afterAction());
        int cols = r.opt("columns", YamlCodec.intRange(1, 16), fallback.columns());
        int width = r.opt("button-width", YamlCodec.intRange(1, 1024), fallback.buttonWidth());
        if (pause && after == AfterAction.NONE) {
            diag.error(r.mapping().span(), r.mapping().path(), "Dialogs with pause=true cannot use after_action=none");
        }
        return new PageDefaults(kind, esc, pause, after, cols, width);
    }

    private static Map<String, Page> decodeLayouts(YamlFieldReader root, PageDefaults defaults, ConfigDiagnostics diag) {
        YamlNode layoutsNode = root.node("layouts");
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
            Page page = pageMap.read(diag, pageReader ->
                    decodePage(pageReader, decodePageDefaults(pageReader, defaults, diag), diag)
            );
            if (page != null) out.put(entry.getKey(), page);
        }
        return out;
    }

    private static @Nullable Page decodePage(YamlFieldReader r, PageDefaults defs, ConfigDiagnostics diag) {
        List<BodyRule> bodies = DialogRuleParser.decodeBodies(r.node("body"), diag);
        List<InputRule> inputs = DialogRuleParser.decodeInputs(r.node("inputs"), diag);
        List<ButtonRule> buttons = DialogRuleParser.decodeButtonsMap(r.node("buttons"), diag);
        ButtonRule yes = DialogRuleParser.decodeSingleButton("yes", r.node("yes"), diag);
        ButtonRule no = DialogRuleParser.decodeSingleButton("no", r.node("no"), diag);
        ButtonRule action = DialogRuleParser.decodeSingleButton("action", r.node("action"), diag);
        ButtonRule exit = DialogRuleParser.decodeSingleButton("exit-action", r.node("exit-action"), diag);
        List<DialogRef> dialogs = r.opt("dialogs", YamlCodec.listOf(DialogActionCodec.DIALOG_REF_CODEC), List.of());
        Kind resolved = resolveKind(defs.kind(), buttons, yes, no, dialogs);
        if (!validatePageKind(resolved, buttons, yes, no, dialogs, r.mapping().span(), r.mapping().path(), diag)) return null;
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
        validateProgram(events.open(), layouts, allSources, span, "events.open", diag);
        validateProgram(events.close(), layouts, allSources, span, "events.close", diag);
        validateProgram(events.cancel(), layouts, allSources, span, "events.cancel", diag);
        for (var e : layouts.entrySet()) {
            validatePageActions(e.getValue(), layouts, allSources, span, "layouts." + e.getKey(), diag);
        }
    }

    private static void validatePageActions(
            Page p, Map<String, Page> layouts, Set<String> allSources, SourceSpan span, String base, ConfigDiagnostics diag
    ) {
        for (BodyRule body : p.bodies()) {
            validateBodyActions(body, layouts, allSources, span, base + ".body." + body.id(), diag);
        }
        for (ButtonRule b : p.buttons()) {
            validateButtonActions(b, layouts, allSources, span, base + ".buttons." + b.id(), diag);
        }
        if (p.yes() != null) validateButtonActions(p.yes(), layouts, allSources, span, base + ".yes", diag);
        if (p.no() != null) validateButtonActions(p.no(), layouts, allSources, span, base + ".no", diag);
        if (p.action() != null) validateButtonActions(p.action(), layouts, allSources, span, base + ".action", diag);
        if (p.exitAction() != null) validateButtonActions(p.exitAction(), layouts, allSources, span, base + ".exit-action", diag);
    }

    private static void validateBodyActions(
            BodyRule rule, Map<String, Page> layouts, Set<String> allSources, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        validateSingleBodyAction(rule.fallbackAction(), layouts, allSources, span, path, diag);
        for (BodyBranch b : rule.branches()) {
            validateSingleBodyAction(b.action(), layouts, allSources, span, path, diag);
            if (b.display() instanceof CustomBodyDisplay custom) {
                custom.collectActions(act -> validateSingleBodyAction(act, layouts, allSources, span, path, diag));
            }
        }
    }

    private static void validateSingleBodyAction(
            ButtonAction action, Map<String, Page> layouts, Set<String> allSources, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (action instanceof NativeAction na) {
            if (na.kind() == NativeActionKind.COMMAND_TEMPLATE) {
                diag.error(span, path, "command_template is only supported on dialog buttons, not body elements");
            }
            return;
        }
        if (action instanceof ServerActions sa && !sa.isEmpty()) {
            validateProgram(sa.program(), layouts, allSources, span, path, diag);
            if (referencesInputParams(sa.program())) {
                diag.warn(span, path, "Dialog body click actions do not submit current form inputs; '{input.*}' reads only previously submitted draft values");
            }
        }
    }

    private static boolean referencesInputParams(ActionProgram program) {
        boolean[] found = {false};
        program.walkNodes(act -> {
            if (!found[0] && nodeReferencesInput(act)) {
                found[0] = true;
            }
        });
        return found[0];
    }

    private static boolean nodeReferencesInput(ActionNode act) {
        if (act instanceof UiAction ui) {
            return uiNodeReferencesInput(ui);
        }
        return coreNodeReferencesInput(act);
    }

    private static boolean coreNodeReferencesInput(ActionNode act) {
        return switch (act) {
            case ActionNode.PlayerCmd n -> hasInputToken(n.command());
            case ActionNode.ConsoleCmd n -> hasInputToken(n.command());
            case ActionNode.Message n -> hasInputToken(n.text());
            case ActionNode.ActionBar n -> hasInputToken(n.text());
            case ActionNode.Title n -> hasInputToken(n.title()) || hasInputToken(n.subtitle());
            case ActionNode.Sound n -> hasInputToken(n.keyExpr())
                    || hasInputToken(n.volumeExpr())
                    || hasInputToken(n.pitchExpr());
            case ActionNode.SetVar n -> hasInputToken(n.value());
            case ActionNode.Switch n -> hasInputToken(n.source());
            case ActionNode.Branch n -> n.condition().toString().contains("{input.");
            default -> false;
        };
    }

    private static boolean uiNodeReferencesInput(UiAction act) {
        return switch (act) {
            case UiAction.OpenView n -> openViewReferencesInput(n);
            case UiAction.SwitchLayout n -> hasInputToken(n.layoutId());
            case UiAction.Filter n -> hasInputToken(n.key()) || hasInputToken(n.value());
            case UiAction.Prompt n -> hasInputToken(n.title())
                    || hasInputToken(n.label())
                    || hasInputToken(n.initial());
            case UiAction.Confirm n -> hasInputToken(n.title()) || hasInputToken(n.body());
            default -> false;
        };
    }

    private static boolean openViewReferencesInput(UiAction.OpenView open) {
        if (hasInputToken(open.targetId()) || hasInputToken(open.layoutId())) return true;
        for (CompiledText val : open.args().values()) {
            if (hasInputToken(val)) return true;
        }
        return false;
    }

    private static boolean hasInputToken(@Nullable CompiledText text) {
        return text != null && text.raw().contains("{input.");
    }

    private static void validateButtonActions(
            ButtonRule rule, Map<String, Page> layouts, Set<String> allSources, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (rule.fallbackAction() instanceof ServerActions sa) validateProgram(sa.program(), layouts, allSources, span, path, diag);
        for (ButtonBranch b : rule.branches()) {
            if (b.action() instanceof ServerActions sa) validateProgram(sa.program(), layouts, allSources, span, path, diag);
        }
    }

    private static void validateProgram(
            ActionProgram program, Map<String, Page> layouts, Set<String> allSources, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        program.walkNodes(act -> {
            if (act instanceof UiAction.Arm) {
                diag.error(span, path, "Action 'arm' is only supported in container views");
            } else if (act instanceof UiAction.SwitchLayout sw && sw.layoutId().isStatic()
                    && !layouts.containsKey(sw.layoutId().raw())) {
                diag.error(span, path, "layout action targets unknown dialog layout '" + sw.layoutId().raw() + "'");
            } else {
                String sourceId = switch (act) {
                    case UiAction.Page p -> p.sourceId();
                    case UiAction.Scroll s -> s.sourceId();
                    case UiAction.Filter f -> f.sourceId();
                    default -> null;
                };
                if (sourceId != null && !allSources.contains(sourceId)) {
                    diag.error(span, path, "Action targets unknown data source '@" + sourceId + "'");
                }
            }
        });
    }
}

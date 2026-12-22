package com.aether.engine.ui.view.dialog;

import com.aether.engine.ui.view.internal.ViewActionParser;
import com.aether.engine.ui.view.internal.ViewParseSupport;
import com.aether.engine.ui.view.core.ViewCondition;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.dialog.DialogElements.BodyBranch;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRule;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonBranch;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonRule;
import com.aether.engine.ui.view.dialog.DialogElements.InputBranch;
import com.aether.engine.ui.view.dialog.DialogElements.InputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.InputRule;
import com.aether.engine.ui.view.dialog.DialogElements.PlainMessageDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import com.aether.engine.ui.view.dialog.DialogElements.SingleOptionInputDisplay;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.aether.engine.ui.view.internal.ViewParseSupport.asOptMap;
import static com.aether.engine.ui.view.internal.ViewParseSupport.asOptSeq;
import static com.aether.engine.ui.view.internal.ViewParseSupport.collectBranches;
import static com.aether.engine.ui.view.internal.ViewParseSupport.decodeOpt;
import static com.aether.engine.ui.view.internal.ViewParseSupport.decodeOptNullable;
import static com.aether.engine.ui.view.internal.ViewParseSupport.overlayMaps;
import static com.aether.engine.ui.view.internal.ViewParseSupport.requireBaseOrBranches;

/**
 * Package-private parser decoding unified base-plus-same-name conditional override lists for
 * Dialog {@code body}, {@code inputs}, and {@code buttons} rules.
 */
final class DialogRuleParser {

    private static final Set<String> BODY_RULE_KEYS = Set.of("type", "source", "per-page", "scroll-step", "display", "body");
    private static final Set<String> BODY_BRANCH_KEYS = Set.of("condition", "type", "display");
    private static final Set<String> INPUT_RULE_KEYS = Set.of("type", "source", "display", "inputs");
    private static final Set<String> INPUT_BRANCH_KEYS = Set.of("condition", "type", "display");
    private static final Set<String> BUTTON_RULE_KEYS = Set.of("source", "per-page", "scroll-step", "display", "actions", "buttons");
    private static final Set<String> BUTTON_BRANCH_KEYS = Set.of("condition", "display", "actions");

    private DialogRuleParser() {}

    static List<BodyRule> decodeBodies(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (node instanceof YamlNode.Seq seq) return decodeShorthandBodyList(seq, diag);
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog 'body' must be a mapping or text list");
            return List.of();
        }
        List<BodyRule> out = new ArrayList<>();
        for (var e : map.entries().entrySet()) {
            BodyRule rule = decodeBodyRule(e.getKey(), e.getValue(), diag);
            if (rule != null) out.add(rule);
        }
        return out;
    }

    private static List<BodyRule> decodeShorthandBodyList(YamlNode.Seq seq, ConfigDiagnostics diag) {
        List<BodyRule> out = new ArrayList<>(seq.size());
        for (int i = 0, n = seq.size(); i < n; i++) {
            CompiledRichText text = ViewParseSupport.PARAM_TEXT.decode(seq.get(i), diag);
            if (text == null) continue;
            BodyDisplay disp = new PlainMessageDisplay(List.of(text), DialogTemplate.DEFAULT_TEXT_WIDTH);
            out.add(new BodyRule("line_" + i, null, 1, 1, List.of(new BodyBranch(ViewCondition.ALWAYS_TRUE, disp))));
        }
        return out;
    }

    private static @Nullable BodyRule decodeBodyRule(String id, YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar sc) {
            BodyDisplay disp = new PlainMessageDisplay(List.of(CompiledRichText.compile(sc.asString())), DialogTemplate.DEFAULT_TEXT_WIDTH);
            return new BodyRule(id, null, 1, 1, List.of(new BodyBranch(ViewCondition.ALWAYS_TRUE, disp)));
        }
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog body entry must be a mapping or string");
            return null;
        }
        diag.warnUnknownKeys(map.section(), BODY_RULE_KEYS);
        String baseType = decodeOpt(map, "type", YamlCodec.NON_BLANK_STRING, "plain_message", diag);
        String sourceId = decodeOptNullable(map, "source", YamlCodec.NON_BLANK_STRING, diag);
        int perPage = decodeOpt(map, "per-page", YamlCodec.intRange(1, 256), DialogTemplate.DEFAULT_SOURCE_PER_PAGE, diag);
        int scrollStep = decodeOpt(map, "scroll-step", YamlCodec.intRange(1, 256), 1, diag);
        if (sourceId == null && map.childAdaptive("scroll-step") != null) {
            diag.warn(map, "scroll-step", "'scroll-step' has no effect without 'source'");
        }
        YamlNode.Mapping baseDisplay = asOptMap(map.childAdaptive("display"), "display", diag);
        YamlNode.Seq branchSeq = asOptSeq(map.childAdaptive("body"), "body", diag);
        if (!requireBaseOrBranches(map, baseDisplay, branchSeq, "Body entry requires 'display' or non-empty 'body' override list", diag)) {
            return null;
        }
        List<BodyBranch> branches = new ArrayList<>();
        boolean closed = collectBranches(branchSeq, n -> decodeBodyBranch(n, baseType, baseDisplay, diag), BodyBranch::condition, branches);
        if (baseDisplay != null && !closed) {
            BodyDisplay disp = decodeBodyDisplay(baseType, baseDisplay, diag);
            if (disp != null) branches.add(new BodyBranch(ViewCondition.ALWAYS_TRUE, disp));
        }
        return branches.isEmpty() ? null : new BodyRule(id, sourceId, perPage, scrollStep, branches);
    }

    private static @Nullable BodyBranch decodeBodyBranch(
            YamlNode node, String baseType, YamlNode.@Nullable Mapping baseDisplay, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Body override branch must be a YAML mapping");
            return null;
        }
        diag.warnUnknownKeys(map.section(), BODY_BRANCH_KEYS);
        ViewCondition cond = decodeOpt(map, "condition", ViewActionParser.CONDITION_CODEC, ViewCondition.ALWAYS_TRUE, diag);
        String type = decodeOpt(map, "type", YamlCodec.NON_BLANK_STRING, baseType, diag);
        YamlNode.Mapping effective = overlayMaps(baseDisplay, asOptMap(map.childAdaptive("display"), "display", diag));
        if (effective == null) {
            diag.error(map.span(), map.path(), "Body branch requires 'display' when parent has no default 'display'");
            return null;
        }
        BodyDisplay disp = decodeBodyDisplay(type, effective, diag);
        return disp == null ? null : new BodyBranch(cond, disp);
    }

    private static @Nullable BodyDisplay decodeBodyDisplay(String type, YamlNode.Mapping display, ConfigDiagnostics diag) {
        YamlCodec<? extends BodyDisplay> codec = DialogElementsCodec.findBodyCodec(type);
        if (codec != null) return codec.decode(display, diag);
        diag.error(display.span(), display.path(), "Unknown dialog body type '" + type + "'");
        return null;
    }

    static List<InputRule> decodeInputs(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog 'inputs' must be a YAML mapping");
            return List.of();
        }
        Set<String> seenKeys = new HashSet<>();
        List<InputRule> out = new ArrayList<>();
        for (var e : map.entries().entrySet()) {
            String wireKey = DialogElementsCodec.normalizeWireKey(e.getKey(), e.getValue().span(), e.getValue().path(), diag);
            if (wireKey == null) continue;
            if (!seenKeys.add(wireKey)) {
                diag.error(e.getValue().span(), e.getValue().path(), "Duplicate normalized input wire key '" + wireKey + "'");
                continue;
            }
            InputRule rule = decodeInputRule(wireKey, e.getValue(), diag);
            if (rule != null) out.add(rule);
        }
        return out;
    }

    private static @Nullable InputRule decodeInputRule(String wireKey, YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog input entry must be a YAML mapping");
            return null;
        }
        diag.warnUnknownKeys(map.section(), INPUT_RULE_KEYS);
        String baseType = decodeOpt(map, "type", YamlCodec.NON_BLANK_STRING, "text", diag);
        String sourceId = decodeOptNullable(map, "source", YamlCodec.NON_BLANK_STRING, diag);
        YamlNode.Mapping baseDisplay = asOptMap(map.childAdaptive("display"), "display", diag);
        YamlNode.Seq branchSeq = asOptSeq(map.childAdaptive("inputs"), "inputs", diag);
        if (!requireBaseOrBranches(map, baseDisplay, branchSeq, "Input entry requires 'display' or non-empty 'inputs' override list", diag)) {
            return null;
        }
        List<InputBranch> branches = new ArrayList<>();
        boolean closed = collectBranches(branchSeq, n -> decodeInputBranch(n, baseType, baseDisplay, sourceId, diag), InputBranch::condition, branches);
        if (baseDisplay != null && !closed) {
            InputDisplay disp = decodeInputDisplay(baseType, baseDisplay, sourceId, diag);
            if (disp != null) branches.add(new InputBranch(ViewCondition.ALWAYS_TRUE, disp));
        }
        return branches.isEmpty() ? null : new InputRule(wireKey, sourceId, branches);
    }

    private static @Nullable InputBranch decodeInputBranch(
            YamlNode node, String baseType, YamlNode.@Nullable Mapping baseDisplay,
            @Nullable String sourceId, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Input override branch must be a YAML mapping");
            return null;
        }
        diag.warnUnknownKeys(map.section(), INPUT_BRANCH_KEYS);
        ViewCondition cond = decodeOpt(map, "condition", ViewActionParser.CONDITION_CODEC, ViewCondition.ALWAYS_TRUE, diag);
        String type = decodeOpt(map, "type", YamlCodec.NON_BLANK_STRING, baseType, diag);
        YamlNode.Mapping effective = overlayMaps(baseDisplay, asOptMap(map.childAdaptive("display"), "display", diag));
        if (effective == null) {
            diag.error(map.span(), map.path(), "Input branch requires 'display' when parent has no default 'display'");
            return null;
        }
        InputDisplay disp = decodeInputDisplay(type, effective, sourceId, diag);
        return disp == null ? null : new InputBranch(cond, disp);
    }

    private static @Nullable InputDisplay decodeInputDisplay(
            String type, YamlNode.Mapping display, @Nullable String sourceId, ConfigDiagnostics diag
    ) {
        YamlCodec<? extends InputDisplay> codec = DialogElementsCodec.findInputCodec(type);
        if (codec == null) {
            diag.error(display.span(), display.path(), "Unknown dialog input type '" + type + "'");
            return null;
        }
        InputDisplay decoded = codec.decode(display, diag);
        if (decoded instanceof SingleOptionInputDisplay so && so.options().isEmpty() && sourceId == null) {
            diag.error(display.span(), display.path(), "single_option input requires non-empty 'options' or 'source'");
            return null;
        }
        return decoded;
    }

    static List<ButtonRule> decodeButtonsMap(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog 'buttons' must be a YAML mapping");
            return List.of();
        }
        List<ButtonRule> out = new ArrayList<>(map.keys().size());
        for (var e : map.entries().entrySet()) {
            ButtonRule rule = decodeSingleButton(e.getKey(), e.getValue(), diag);
            if (rule != null) out.add(rule);
        }
        return out;
    }

    static @Nullable ButtonRule decodeSingleButton(String id, @Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return null;
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog button '" + id + "' must be a YAML mapping");
            return null;
        }
        diag.warnUnknownKeys(map.section(), BUTTON_RULE_KEYS);
        String sourceId = decodeOptNullable(map, "source", YamlCodec.NON_BLANK_STRING, diag);
        int perPage = decodeOpt(map, "per-page", YamlCodec.intRange(1, 256), DialogTemplate.DEFAULT_SOURCE_PER_PAGE, diag);
        int scrollStep = decodeOpt(map, "scroll-step", YamlCodec.intRange(1, 256), 1, diag);
        if (sourceId == null && map.childAdaptive("scroll-step") != null) {
            diag.warn(map, "scroll-step", "'scroll-step' has no effect without 'source'");
        }
        YamlNode.Mapping baseDisplay = asOptMap(map.childAdaptive("display"), "display", diag);
        ButtonAction baseAction = decodeOpt(map, "actions", DialogActionCodec.BUTTON_ACTION_CODEC, ServerActions.EMPTY, diag);
        YamlNode.Seq branchSeq = asOptSeq(map.childAdaptive("buttons"), "buttons", diag);
        if (!requireBaseOrBranches(map, baseDisplay, branchSeq, "Button '" + id + "' requires 'display' or non-empty 'buttons' override list", diag)) {
            return null;
        }
        List<ButtonBranch> branches = new ArrayList<>();
        boolean closed = collectBranches(branchSeq, n -> decodeButtonBranch(n, baseDisplay, diag), ButtonBranch::condition, branches);
        if (baseDisplay != null && !closed) {
            ButtonDisplay disp = DialogElementsCodec.BUTTON_DISPLAY_CODEC.decode(baseDisplay, diag);
            if (disp != null) branches.add(new ButtonBranch(ViewCondition.ALWAYS_TRUE, disp, baseAction, false));
        }
        return branches.isEmpty() ? null : new ButtonRule(id, sourceId, perPage, scrollStep, branches, baseAction);
    }

    private static @Nullable ButtonBranch decodeButtonBranch(
            YamlNode node, YamlNode.@Nullable Mapping baseDisplay, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Button override branch must be a YAML mapping");
            return null;
        }
        diag.warnUnknownKeys(map.section(), BUTTON_BRANCH_KEYS);
        ViewCondition cond = decodeOpt(map, "condition", ViewActionParser.CONDITION_CODEC, ViewCondition.ALWAYS_TRUE, diag);
        YamlNode.Mapping effective = overlayMaps(baseDisplay, asOptMap(map.childAdaptive("display"), "display", diag));
        if (effective == null) {
            diag.error(map.span(), map.path(), "Button branch requires 'display' when parent has no default 'display'");
            return null;
        }
        ButtonDisplay disp = DialogElementsCodec.BUTTON_DISPLAY_CODEC.decode(effective, diag);
        boolean explicit = map.childAdaptive("actions") != null;
        ButtonAction act = explicit
                ? decodeOpt(map, "actions", DialogActionCodec.BUTTON_ACTION_CODEC, ServerActions.EMPTY, diag)
                : ServerActions.EMPTY;
        return disp == null ? null : new ButtonBranch(cond, disp, act, explicit);
    }
}

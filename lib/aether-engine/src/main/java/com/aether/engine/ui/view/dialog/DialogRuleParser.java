package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ConditionExpr;
import com.aether.engine.ui.view.internal.UiActionParser;
import com.aether.engine.ui.view.internal.ViewParseSupport;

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

import static com.aether.engine.ui.view.internal.ViewParseSupport.collectBranches;
import static com.aether.engine.ui.view.internal.ViewParseSupport.overlayMaps;
import static com.aether.engine.ui.view.internal.ViewParseSupport.requireBaseOrBranches;

/**
 * Package-private parser decoding unified base-plus-same-name conditional override lists for
 * Dialog {@code body}, {@code inputs}, and {@code buttons} rules.
 */
final class DialogRuleParser {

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
            BodyDisplay disp = new PlainMessageDisplay(List.of(text), DialogTemplate.DEFAULT_TEXT_WIDTH, List.of());
            out.add(new BodyRule(
                    "line_" + i, null, 1, 1,
                    List.of(new BodyBranch(ConditionExpr.ALWAYS_TRUE, disp, ServerActions.EMPTY, false)),
                    ServerActions.EMPTY
            ));
        }
        return out;
    }

    private static @Nullable BodyRule decodeBodyRule(String id, YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar sc) {
            BodyDisplay disp = new PlainMessageDisplay(
                    List.of(CompiledRichText.compile(sc.asString())), DialogTemplate.DEFAULT_TEXT_WIDTH, List.of()
            );
            return new BodyRule(
                    id, null, 1, 1,
                    List.of(new BodyBranch(ConditionExpr.ALWAYS_TRUE, disp, ServerActions.EMPTY, false)),
                    ServerActions.EMPTY
            );
        }
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Dialog body entry must be a mapping or string");
            return null;
        }
        return map.read(diag, r -> {
            String baseType = r.opt("type", YamlCodec.NON_BLANK_STRING, "plain_message");
            String sourceId = r.optNullable("source", YamlCodec.NON_BLANK_STRING);
            int perPage = r.opt("per-page", YamlCodec.intRange(1, 256), DialogTemplate.DEFAULT_SOURCE_PER_PAGE);
            int scrollStep = r.opt("scroll-step", YamlCodec.intRange(1, 256), 1);
            if (sourceId == null && r.has("scroll-step")) {
                diag.warn(map, "scroll-step", "'scroll-step' has no effect without 'source'");
            }
            YamlNode.Mapping baseDisplay = r.optMapping("display");
            ButtonAction baseAction = r.opt("actions", DialogActionCodec.BUTTON_ACTION_CODEC, ServerActions.EMPTY);
            YamlNode.Seq branchSeq = r.optSeq("body");
            if (!requireBaseOrBranches(map, baseDisplay, branchSeq, "Body entry requires 'display' or non-empty 'body' override list", diag)) {
                return null;
            }
            boolean hasSource = sourceId != null;
            List<BodyBranch> branches = new ArrayList<>();
            boolean closed = collectBranches(
                    branchSeq, n -> decodeBodyBranch(n, baseType, baseDisplay, hasSource, diag), BodyBranch::condition, branches
            );
            if (baseDisplay != null && !closed) {
                BodyDisplay disp = decodeBodyDisplay(baseType, baseDisplay, hasSource, diag);
                if (disp != null) {
                    branches.add(new BodyBranch(ConditionExpr.ALWAYS_TRUE, disp, baseAction, false));
                }
            }
            return branches.isEmpty() ? null : new BodyRule(id, sourceId, perPage, scrollStep, branches, baseAction);
        });
    }

    private static @Nullable BodyBranch decodeBodyBranch(
            YamlNode node, String baseType, YamlNode.@Nullable Mapping baseDisplay, boolean hasSource, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Body override branch must be a YAML mapping");
            return null;
        }
        return map.read(diag, r -> {
            ConditionExpr cond = r.opt("condition", UiActionParser.CONDITION_CODEC, ConditionExpr.ALWAYS_TRUE);
            String type = r.opt("type", YamlCodec.NON_BLANK_STRING, baseType);
            YamlNode.Mapping effective = overlayMaps(baseDisplay, r.optMapping("display"));
            boolean explicit = r.has("actions");
            ButtonAction act = explicit
                    ? r.opt("actions", DialogActionCodec.BUTTON_ACTION_CODEC, ServerActions.EMPTY)
                    : ServerActions.EMPTY;
            if (effective == null) {
                diag.error(map.span(), map.path(), "Body branch requires 'display' when parent has no default 'display'");
                return null;
            }
            BodyDisplay disp = decodeBodyDisplay(type, effective, hasSource, diag);
            return disp == null ? null : new BodyBranch(cond, disp, act, explicit);
        });
    }

    private static @Nullable BodyDisplay decodeBodyDisplay(
            String type, YamlNode.Mapping display, boolean hasSource, ConfigDiagnostics diag
    ) {
        YamlCodec<? extends BodyDisplay> codec = DialogElementsCodec.findBodyCodec(type, hasSource);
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
        return map.read(diag, r -> {
            String baseType = r.opt("type", YamlCodec.NON_BLANK_STRING, "text");
            String sourceId = r.optNullable("source", YamlCodec.NON_BLANK_STRING);
            YamlNode.Mapping baseDisplay = r.optMapping("display");
            YamlNode.Seq branchSeq = r.optSeq("inputs");
            if (!requireBaseOrBranches(map, baseDisplay, branchSeq, "Input entry requires 'display' or non-empty 'inputs' override list", diag)) {
                return null;
            }
            List<InputBranch> branches = new ArrayList<>();
            boolean closed = collectBranches(branchSeq, n -> decodeInputBranch(n, baseType, baseDisplay, sourceId, diag), InputBranch::condition, branches);
            if (baseDisplay != null && !closed) {
                InputDisplay disp = decodeInputDisplay(baseType, baseDisplay, sourceId, diag);
                if (disp != null) branches.add(new InputBranch(ConditionExpr.ALWAYS_TRUE, disp));
            }
            return branches.isEmpty() ? null : new InputRule(wireKey, sourceId, branches);
        });
    }

    private static @Nullable InputBranch decodeInputBranch(
            YamlNode node, String baseType, YamlNode.@Nullable Mapping baseDisplay,
            @Nullable String sourceId, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Input override branch must be a YAML mapping");
            return null;
        }
        return map.read(diag, r -> {
            ConditionExpr cond = r.opt("condition", UiActionParser.CONDITION_CODEC, ConditionExpr.ALWAYS_TRUE);
            String type = r.opt("type", YamlCodec.NON_BLANK_STRING, baseType);
            YamlNode.Mapping effective = overlayMaps(baseDisplay, r.optMapping("display"));
            if (effective == null) {
                diag.error(map.span(), map.path(), "Input branch requires 'display' when parent has no default 'display'");
                return null;
            }
            InputDisplay disp = decodeInputDisplay(type, effective, sourceId, diag);
            return disp == null ? null : new InputBranch(cond, disp);
        });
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
        return map.read(diag, r -> {
            String sourceId = r.optNullable("source", YamlCodec.NON_BLANK_STRING);
            int perPage = r.opt("per-page", YamlCodec.intRange(1, 256), DialogTemplate.DEFAULT_SOURCE_PER_PAGE);
            int scrollStep = r.opt("scroll-step", YamlCodec.intRange(1, 256), 1);
            if (sourceId == null && r.has("scroll-step")) {
                diag.warn(map, "scroll-step", "'scroll-step' has no effect without 'source'");
            }
            YamlNode.Mapping baseDisplay = r.optMapping("display");
            ButtonAction baseAction = r.opt("actions", DialogActionCodec.BUTTON_ACTION_CODEC, ServerActions.EMPTY);
            YamlNode.Seq branchSeq = r.optSeq("buttons");
            if (!requireBaseOrBranches(map, baseDisplay, branchSeq, "Button '" + id + "' requires 'display' or non-empty 'buttons' override list", diag)) {
                return null;
            }
            List<ButtonBranch> branches = new ArrayList<>();
            boolean closed = collectBranches(branchSeq, n -> decodeButtonBranch(n, baseDisplay, diag), ButtonBranch::condition, branches);
            if (baseDisplay != null && !closed) {
                ButtonDisplay disp = DialogElementsCodec.BUTTON_DISPLAY_CODEC.decode(baseDisplay, diag);
                if (disp != null) branches.add(new ButtonBranch(ConditionExpr.ALWAYS_TRUE, disp, baseAction, false));
            }
            return branches.isEmpty() ? null : new ButtonRule(id, sourceId, perPage, scrollStep, branches, baseAction);
        });
    }

    private static @Nullable ButtonBranch decodeButtonBranch(
            YamlNode node, YamlNode.@Nullable Mapping baseDisplay, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Button override branch must be a YAML mapping");
            return null;
        }
        return map.read(diag, r -> {
            ConditionExpr cond = r.opt("condition", UiActionParser.CONDITION_CODEC, ConditionExpr.ALWAYS_TRUE);
            YamlNode.Mapping effective = overlayMaps(baseDisplay, r.optMapping("display"));
            boolean explicit = r.has("actions");
            ButtonAction act = explicit
                    ? r.opt("actions", DialogActionCodec.BUTTON_ACTION_CODEC, ServerActions.EMPTY)
                    : ServerActions.EMPTY;
            if (effective == null) {
                diag.error(map.span(), map.path(), "Button branch requires 'display' when parent has no default 'display'");
                return null;
            }
            ButtonDisplay disp = DialogElementsCodec.BUTTON_DISPLAY_CODEC.decode(effective, diag);
            return disp == null ? null : new ButtonBranch(cond, disp, act, explicit);
        });
    }
}

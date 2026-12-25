package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.registry.AssetKey;
import com.aether.engine.ui.view.internal.UiActionParser;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.NativeAction;
import com.aether.engine.ui.view.dialog.DialogElements.NativeActionKind;
import com.aether.engine.ui.view.dialog.DialogElements.RefKind;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private {@link YamlCodec} parsers for dialog button actions (native client actions vs.
 * server {@link ActionProgram} pipelines), callback durations, and {@code dialog_list} references.
 */
final class DialogActionCodec {

    static final YamlCodec<ButtonAction> BUTTON_ACTION_CODEC = DialogActionCodec::decodeButtonAction;
    static final YamlCodec<Long> DURATION_SECONDS_CODEC = DialogActionCodec::decodeDurationSeconds;
    static final YamlCodec<DialogRef> DIALOG_REF_CODEC = YamlCodec.NON_BLANK_STRING.flatMap(DialogActionCodec::parseDialogRef);

    private static final Map<String, NativeActionKind> NATIVE_VERBS = Map.of(
            "url", NativeActionKind.URL,
            "openurl", NativeActionKind.URL,
            "copy", NativeActionKind.COPY,
            "copytoclipboard", NativeActionKind.COPY,
            "suggest", NativeActionKind.SUGGEST,
            "suggestcommand", NativeActionKind.SUGGEST,
            "showdialog", NativeActionKind.SHOW_DIALOG,
            "commandtemplate", NativeActionKind.COMMAND_TEMPLATE
    );

    private DialogActionCodec() {}

    private static @Nullable ButtonAction decodeButtonAction(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "Dialog button 'actions' must be a YAML list");
            return null;
        }
        if (seq.isEmpty()) return ServerActions.EMPTY;
        for (int i = 0, n = seq.size(); i < n; i++) {
            if (!(seq.get(i) instanceof YamlNode.Scalar sc)) continue;
            NativeActionKind nativeKind = detectNativeKind(sc.asString());
            if (nativeKind == null) continue;
            if (n > 1) {
                diag.error(sc.span(), sc.path(), "Native client action cannot be combined with other actions on the same button");
                return null;
            }
            return compileNativeAction(nativeKind, sc.asString(), sc.span(), sc.path(), diag);
        }
        ActionProgram serverProgram = UiActionParser.ACTION_PROGRAM_CODEC.decode(seq, diag);
        return serverProgram == null ? null : new ServerActions(serverProgram);
    }

    private static @Nullable NativeActionKind detectNativeKind(String raw) {
        int colon = raw.indexOf(':');
        if (colon <= 0) return null;
        return NATIVE_VERBS.get(YamlCodec.normalizeKey(raw.substring(0, colon)));
    }

    private static @Nullable NativeAction compileNativeAction(
            NativeActionKind kind, String raw, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String arg = raw.substring(raw.indexOf(':') + 1).strip();
        if (arg.isEmpty()) {
            diag.error(span, path, "Native dialog action '" + kind + "' requires a non-blank value");
            return null;
        }
        CompiledRichText compiled = CompiledRichText.compile(arg);
        if (compiled.isStatic() && !validateStaticNativeArg(kind, arg, span, path, diag)) return null;
        if (kind == NativeActionKind.COMMAND_TEMPLATE && !validateCommandTemplate(arg, span, path, diag)) return null;
        return new NativeAction(kind, compiled);
    }

    private static boolean validateStaticNativeArg(
            NativeActionKind kind, String value, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (kind == NativeActionKind.URL) return validateHttpUrl(value, span, path, diag);
        if (kind == NativeActionKind.SHOW_DIALOG && AssetKey.tryParse(value) == null) {
            diag.error(span, path, "Invalid dialog key '" + value + "'");
            return false;
        }
        return true;
    }

    private static boolean validateHttpUrl(String value, SourceSpan span, String path, ConfigDiagnostics diag) {
        try {
            String scheme = URI.create(value).getScheme();
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) return true;
            diag.error(span, path, "Dialog URL must use http or https scheme: '" + value + "'");
            return false;
        } catch (IllegalArgumentException ex) {
            diag.error(span, path, "Invalid URL '" + value + "'");
            return false;
        }
    }

    private static boolean validateCommandTemplate(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        for (int i = 0, n = raw.length(); i < n; i++) {
            if (Character.isISOControl(raw.charAt(i))) {
                diag.error(span, path, "command_template cannot contain control characters");
                return false;
            }
            if (raw.charAt(i) != '$' || i + 1 >= n || raw.charAt(i + 1) != '(') continue;
            int close = raw.indexOf(')', i + 2);
            if (!isValidMacroKey(raw, i + 2, close)) {
                diag.error(span, path, "Invalid $(key) macro in command_template");
                return false;
            }
            i = close;
        }
        return true;
    }

    private static boolean isValidMacroKey(String raw, int start, int end) {
        if (end <= start) return false;
        for (int j = start; j < end; j++) {
            char m = raw.charAt(j);
            boolean ok = (m >= 'a' && m <= 'z') || (m >= 'A' && m <= 'Z') || (m >= '0' && m <= '9') || m == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static @Nullable Long decodeDurationSeconds(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Scalar sc)) {
            diag.error(node.span(), node.path(), "Expected duration (e.g. '300', '5m', '30s')");
            return null;
        }
        if (sc.value() instanceof Number num) return validateDurationSec(num.longValue(), sc, diag);
        String raw = sc.asString().strip().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) {
            diag.error(sc.span(), sc.path(), "Duration cannot be blank");
            return null;
        }
        return parseDurationString(raw, sc, diag);
    }

    private static @Nullable Long parseDurationString(String raw, YamlNode node, ConfigDiagnostics diag) {
        long mult = durationUnitMultiplier(raw);
        String digits = mult > 1L || raw.endsWith("s") ? raw.substring(0, raw.length() - 1) : raw;
        if (!ConditionExpr.isStrictInteger(digits)) {
            diag.error(node.span(), node.path(), "Invalid duration '" + raw + "'");
            return null;
        }
        return validateDurationSec(Long.parseLong(digits) * mult, node, diag);
    }

    private static long durationUnitMultiplier(String raw) {
        if (raw.endsWith("h")) return 3600L;
        if (raw.endsWith("m")) return 60L;
        return 1L;
    }

    private static @Nullable Long validateDurationSec(long sec, YamlNode node, ConfigDiagnostics diag) {
        if (sec < 1L || sec > 86_400L) {
            diag.error(node.span(), node.path(), "Duration must be between 1s and 24h, got " + sec + "s");
            return null;
        }
        return sec;
    }

    private static @Nullable DialogRef parseDialogRef(String raw, YamlNode node, ConfigDiagnostics diag) {
        int colon = raw.indexOf(':');
        if (colon <= 0 || colon >= raw.length() - 1) {
            diag.error(node.span(), node.path(), "Expected '<dialog|registry|tag>:<id>', got '" + raw + "'");
            return null;
        }
        String head = YamlCodec.normalizeKey(raw.substring(0, colon));
        String target = raw.substring(colon + 1).strip();
        RefKind kind = switch (head) {
            case "dialog" -> RefKind.DIALOG;
            case "registry" -> RefKind.REGISTRY;
            case "tag" -> RefKind.TAG;
            default -> null;
        };
        if (kind == null || target.isEmpty()) {
            diag.error(node.span(), node.path(), "Unknown dialog reference prefix in '" + raw + "'");
            return null;
        }
        if (kind != RefKind.DIALOG && !Key.parseable(target)) {
            diag.error(node.span(), node.path(), "Invalid namespaced key in dialog reference '" + raw + "'");
            return null;
        }
        return new DialogRef(kind, target);
    }
}

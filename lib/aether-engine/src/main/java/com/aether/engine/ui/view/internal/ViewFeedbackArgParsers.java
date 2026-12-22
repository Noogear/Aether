package com.aether.engine.ui.view.internal;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewCondition;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;

import static com.aether.engine.ui.view.internal.ViewActionArgParsers.err;
import static com.aether.engine.ui.view.internal.ViewActionArgParsers.splitChar;
import static com.aether.engine.ui.view.internal.ViewActionArgParsers.splitWhitespace;

/** Package-private argument parsers for feedback and prompt/confirm {@link ViewAction} verbs. */
final class ViewFeedbackArgParsers {

    private static final CompiledRichText DEFAULT_OK = CompiledRichText.compile("<green><lang:gui.yes>");
    private static final CompiledRichText DEFAULT_CANCEL = CompiledRichText.compile("<gray><lang:gui.no>");

    private ViewFeedbackArgParsers() {}

    static @Nullable ViewAction parseSound(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitWhitespace(arg);
        if (parts.isEmpty() || parts.size() > 3) {
            return err(diag, span, path, "sound expects '<key> [<vol> [<pitch>]]', got '" + arg + "'");
        }
        CompiledRichText keyExpr = CompiledRichText.compile(parts.get(0));
        Key staticKey = keyExpr.isStatic() ? parseSoundKey(parts.get(0), span, path, diag) : null;
        if (keyExpr.isStatic() && staticKey == null) return null;
        String volRaw = parts.size() >= 2 ? parts.get(1) : "1.0";
        String pitchRaw = parts.size() == 3 ? parts.get(2) : "1.0";
        CompiledRichText volExpr = CompiledRichText.compile(volRaw);
        CompiledRichText pitchExpr = CompiledRichText.compile(pitchRaw);
        float staticVol = parseStaticFloat(volExpr, volRaw, 0.0F, ViewAction.MAX_SOUND_VOLUME, "volume", span, path, diag);
        float staticPitch = parseStaticFloat(pitchExpr, pitchRaw, 0.0F, ViewAction.MAX_SOUND_PITCH, "pitch", span, path, diag);
        return (Float.isNaN(staticVol) || Float.isNaN(staticPitch))
                ? null : new ViewAction.Sound(keyExpr, staticKey, volExpr, staticVol, pitchExpr, staticPitch);
    }

    static @Nullable ViewAction parsePrompt(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.size() < 3 || parts.size() > 5) {
            return err(diag, span, path, "prompt expects '<var>;<title>;<label>[;<initial>;<maxLen>]'");
        }
        String varKey = parts.get(0).strip();
        if (varKey.isEmpty()) return err(diag, span, path, "prompt variable name cannot be blank");
        Integer maxLen = parts.size() == 5 && !parts.get(4).isBlank()
                ? parseIntInRange(parts.get(4).strip(), 1, ViewAction.MAX_PROMPT_LENGTH, "prompt maxLength", span, path, diag)
                : ViewAction.DEFAULT_PROMPT_LENGTH;
        if (maxLen == null) return null;
        return new ViewAction.Prompt(varKey, CompiledRichText.compile(parts.get(1)), CompiledRichText.compile(parts.get(2)),
                CompiledRichText.compile(parts.size() >= 4 ? parts.get(3) : ""), maxLen);
    }

    static @Nullable ViewAction parseConfirm(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.size() < 2 || parts.size() > 4) {
            return err(diag, span, path, "confirm expects '<title>;<body>[;<ok>;<cancel>]'");
        }
        CompiledRichText ok = parts.size() >= 3 && !parts.get(2).isBlank() ? CompiledRichText.compile(parts.get(2)) : DEFAULT_OK;
        CompiledRichText cancel = parts.size() == 4 && !parts.get(3).isBlank() ? CompiledRichText.compile(parts.get(3)) : DEFAULT_CANCEL;
        return new ViewAction.Confirm(CompiledRichText.compile(parts.get(0)), CompiledRichText.compile(parts.get(1)), ok, cancel);
    }

    static @Nullable ViewAction parseTitle(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.isEmpty() || parts.size() > 5) {
            return err(diag, span, path, "title expects '<title>[;<subtitle>[;<in>;<stay>;<out>]]'");
        }
        Integer in = parseOptionalInt(parts, 2, ViewAction.DEFAULT_TITLE_FADE_IN, 0, ViewAction.MAX_TITLE_FADE, "fadeIn", span, path, diag);
        Integer stay = parseOptionalInt(parts, 3, ViewAction.DEFAULT_TITLE_STAY, 0, ViewAction.MAX_TITLE_STAY, "stay", span, path, diag);
        Integer out = parseOptionalInt(parts, 4, ViewAction.DEFAULT_TITLE_FADE_OUT, 0, ViewAction.MAX_TITLE_FADE, "fadeOut", span, path, diag);
        if (in == null || stay == null || out == null) return null;
        return new ViewAction.Title(CompiledRichText.compile(parts.get(0)),
                CompiledRichText.compile(parts.size() >= 2 ? parts.get(1) : ""), in, stay, out);
    }

    static @Nullable Key parseSoundKeyOrNull(String raw) {
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        int colon = norm.indexOf(':');
        String ns = colon > 0 ? norm.substring(0, colon) : "minecraft";
        String val = colon > 0 ? norm.substring(colon + 1) : norm;
        return (Key.parseableNamespace(ns) && Key.parseableValue(val)) ? Key.key(ns, val) : null;
    }

    private static @Nullable Key parseSoundKey(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        Key key = parseSoundKeyOrNull(raw);
        if (key != null) return key;
        diag.error(span, path, "Invalid sound key '" + raw + "'");
        return null;
    }

    private static @Nullable Integer parseOptionalInt(
            List<String> parts, int idx, int def, int min, int max, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        return (parts.size() <= idx || parts.get(idx).isBlank())
                ? def : parseIntInRange(parts.get(idx).strip(), min, max, label, span, path, diag);
    }

    private static float parseStaticFloat(
            CompiledRichText expr, String raw, float min, float max, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (!expr.isStatic()) return 1.0F;
        Double val = ViewCondition.parseFiniteDouble(raw);
        if (val == null || val < min || val > max) {
            diag.error(span, path, "Invalid sound " + label + " '" + raw + "' (expected [" + min + ", " + max + "])");
            return Float.NaN;
        }
        return val.floatValue();
    }

    private static @Nullable Integer parseIntInRange(
            String raw, int min, int max, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (!ViewCondition.isStrictInteger(raw)) {
            diag.error(span, path, "Invalid integer for " + label + ": '" + raw + "'");
            return null;
        }
        long val = Long.parseLong(raw);
        if (val < min || val > max) {
            diag.error(span, path, label + " out of range [" + min + ", " + max + "]: " + val);
            return null;
        }
        return (int) val;
    }
}

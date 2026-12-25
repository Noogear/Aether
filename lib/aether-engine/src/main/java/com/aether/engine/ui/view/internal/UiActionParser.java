package com.aether.engine.ui.view.internal;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.registry.AssetKey;
import com.aether.engine.ui.menu.SlotConfirmTracker;
import com.aether.engine.ui.view.core.UiAction;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Engine-internal action parser binding the 11 {@link UiAction} control verbs onto
 * {@link ActionParser} without exposing an external action registry.
 */
public final class UiActionParser {

    private static final Map<String, ActionParser.VerbCompiler> UI_VERBS = Map.ofEntries(
            Map.entry("open", (src, arg, s, p, d) -> rejectSource(src, "open", s, p, d) ? null : UiActionArgParsers.parseOpen(arg, s, p, d)),
            Map.entry("page", UiActionArgParsers::parsePage),
            Map.entry("scroll", UiActionArgParsers::parseScroll),
            Map.entry("layout", UiActionParser::compileLayout),
            Map.entry("filter", UiActionArgParsers::parseFilter),
            Map.entry("refresh", UiActionParser::compileRefresh),
            Map.entry("back", UiActionParser::compileBack),
            Map.entry("close", UiActionParser::compileClose),
            Map.entry("prompt", (src, arg, s, p, d) -> rejectSource(src, "prompt", s, p, d) ? null : UiActionArgParsers.parsePrompt(arg, s, p, d)),
            Map.entry("confirm", (src, arg, s, p, d) -> rejectSource(src, "confirm", s, p, d) ? null : UiActionArgParsers.parseConfirm(arg, s, p, d)),
            Map.entry("arm", UiActionParser::compileArm)
    );

    private static final ActionParser PARSER = ActionParser.withExtensions(UI_VERBS, null);

    public static final YamlCodec<ConditionExpr> CONDITION_CODEC = PARSER.conditionCodec();
    public static final YamlCodec<ActionNode> ACTION_NODE_CODEC = PARSER.nodeCodec();
    public static final YamlCodec<ActionProgram> ACTION_PROGRAM_CODEC = PARSER.programCodec();
    public static final YamlCodec<UiAction.Script> SCRIPT_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            ACTION_PROGRAM_CODEC.map(UiAction.Script::ofAll),
            YamlCodec.enumKeyMapOf(UiAction.ClickTrigger.class, ACTION_PROGRAM_CODEC).map(UiAction.Script::ofTriggers)
    );

    private UiActionParser() {}

    public static @Nullable Key parseSoundKeyOrNull(String raw) {
        AssetKey key = ActionParser.parseSoundKeyOrNull(raw);
        return key != null ? Key.key(key.namespace(), key.path()) : null;
    }

    private static @Nullable ActionNode compileLayout(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rejectSource(src, "layout", s, p, d)) {
            return null;
        }
        if (arg.isEmpty()) {
            d.error(s, p, "Action 'layout' requires an argument");
            return null;
        }
        return new UiAction.SwitchLayout(CompiledText.compile(arg));
    }

    private static @Nullable ActionNode compileRefresh(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rejectSource(src, "refresh", s, p, d)) {
            return null;
        }
        if (arg.isEmpty()) {
            return UiAction.Refresh.FULL;
        }
        List<String> parts = ActionParser.splitChar(arg, ',');
        char[] symbols = new char[parts.size()];
        for (int i = 0, n = parts.size(); i < n; i++) {
            String sym = parts.get(i).strip();
            if (sym.length() != 1) {
                d.error(s, p, "refresh symbol must be 1 char, got '" + sym + "'");
                return null;
            }
            symbols[i] = sym.charAt(0);
        }
        return new UiAction.Refresh(symbols);
    }

    private static @Nullable ActionNode compileBack(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rejectSource(src, "back", s, p, d)) {
            return null;
        }
        if (arg.isEmpty()) {
            return new UiAction.Back(false);
        }
        if ("silent".equalsIgnoreCase(arg)) {
            return new UiAction.Back(true);
        }
        d.error(s, p, "back accepts no argument or 'silent', got '" + arg + "'");
        return null;
    }

    private static @Nullable ActionNode compileClose(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rejectSource(src, "close", s, p, d)) {
            return null;
        }
        if (arg.isEmpty()) {
            return new UiAction.Close(false);
        }
        if ("silent".equalsIgnoreCase(arg)) {
            return new UiAction.Close(true);
        }
        d.error(s, p, "close accepts no argument or 'silent', got '" + arg + "'");
        return null;
    }

    private static @Nullable ActionNode compileArm(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rejectSource(src, "arm", s, p, d)) {
            return null;
        }
        if (arg.isEmpty()) {
            return new UiAction.Arm(SlotConfirmTracker.DEFAULT_WINDOW_MS);
        }
        if (!ConditionExpr.isStrictInteger(arg)) {
            d.error(s, p, "arm expects milliseconds integer, got '" + arg + "'");
            return null;
        }
        long ms = Long.parseLong(arg);
        if (ms < 250L || ms > 30_000L) {
            d.error(s, p, "arm window must be in [250, 30000], got " + ms);
            return null;
        }
        return new UiAction.Arm(ms);
    }

    private static boolean rejectSource(@Nullable String src, String verb, SourceSpan s, String p, ConfigDiagnostics d) {
        if (src == null) {
            return false;
        }
        d.error(s, p, "Action '" + verb + "' does not support '@" + src + "' source qualifier");
        return true;
    }
}

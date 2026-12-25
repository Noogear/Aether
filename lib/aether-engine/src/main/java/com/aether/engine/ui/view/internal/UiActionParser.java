package com.aether.engine.ui.view.internal;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.execution.ActionArgParsers;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.ui.menu.SlotConfirmTracker;
import com.aether.engine.ui.view.core.UiAction;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Engine-internal action parser binding the 11 {@link UiAction} control verbs onto
 * {@link ActionParser} without exposing an external action registry.
 */
public final class UiActionParser {

    private static final Map<String, ActionParser.VerbCompiler> UI_VERBS = Map.ofEntries(
            Map.entry("open", (src, arg, s, p, d) -> ActionArgParsers.rejectSource(src, "open", s, p, d) ? null : UiActionArgParsers.parseOpen(arg, s, p, d)),
            Map.entry("page", UiActionArgParsers::parsePage),
            Map.entry("scroll", UiActionArgParsers::parseScroll),
            Map.entry("layout", UiActionParser::compileLayout),
            Map.entry("filter", UiActionArgParsers::parseFilter),
            Map.entry("refresh", UiActionParser::compileRefresh),
            Map.entry("back", (src, arg, s, p, d) -> compileOptionalSilent(src, arg, "back", UiAction.Back::new, s, p, d)),
            Map.entry("close", (src, arg, s, p, d) -> compileOptionalSilent(src, arg, "close", UiAction.Close::new, s, p, d)),
            Map.entry("prompt", (src, arg, s, p, d) -> ActionArgParsers.rejectSource(src, "prompt", s, p, d) ? null : UiActionArgParsers.parsePrompt(arg, s, p, d)),
            Map.entry("confirm", (src, arg, s, p, d) -> ActionArgParsers.rejectSource(src, "confirm", s, p, d) ? null : UiActionArgParsers.parseConfirm(arg, s, p, d)),
            Map.entry("arm", UiActionParser::compileArm)
    );

    private static final ActionParser PARSER = ActionParser.withExtensions(UI_VERBS, null);

    public static final YamlCodec<ConditionExpr> CONDITION_CODEC = PARSER.conditionCodec();
    public static final YamlCodec<ActionProgram> ACTION_PROGRAM_CODEC = PARSER.programCodec();
    public static final YamlCodec<UiAction.Script> SCRIPT_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            ACTION_PROGRAM_CODEC.map(UiAction.Script::ofAll),
            YamlCodec.enumKeyMapOf(UiAction.ClickTrigger.class, ACTION_PROGRAM_CODEC).map(UiAction.Script::ofTriggers)
    );

    private UiActionParser() {}

    @FunctionalInterface
    private interface SilentFactory {
        ActionNode create(boolean silent);
    }

    private static @Nullable ActionNode compileLayout(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (ActionArgParsers.rejectSource(src, "layout", s, p, d)) return null;
        if (arg.isEmpty()) return ActionArgParsers.err(d, s, p, "Action 'layout' requires an argument");
        return new UiAction.SwitchLayout(CompiledText.compile(arg));
    }

    private static @Nullable ActionNode compileRefresh(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (ActionArgParsers.rejectSource(src, "refresh", s, p, d)) return null;
        if (arg.isEmpty()) return UiAction.Refresh.FULL;
        List<String> parts = ActionArgParsers.splitChar(arg, ',');
        char[] symbols = new char[parts.size()];
        for (int i = 0, n = parts.size(); i < n; i++) {
            String sym = parts.get(i).strip();
            if (sym.length() != 1) return ActionArgParsers.err(d, s, p, "refresh symbol must be 1 char, got '" + sym + "'");
            symbols[i] = sym.charAt(0);
        }
        return new UiAction.Refresh(symbols);
    }

    private static @Nullable ActionNode compileOptionalSilent(
            @Nullable String src, String arg, String verb, SilentFactory factory,
            SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (ActionArgParsers.rejectSource(src, verb, s, p, d)) return null;
        if (arg.isEmpty()) return factory.create(false);
        if ("silent".equalsIgnoreCase(arg)) return factory.create(true);
        return ActionArgParsers.err(d, s, p, verb + " accepts no argument or 'silent', got '" + arg + "'");
    }

    private static @Nullable ActionNode compileArm(
            @Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (ActionArgParsers.rejectSource(src, "arm", s, p, d)) return null;
        if (arg.isEmpty()) return new UiAction.Arm(SlotConfirmTracker.DEFAULT_WINDOW_MS);
        Integer ms = ActionArgParsers.parseIntInRange(arg, 250, 30_000, "arm window", s, p, d);
        return ms == null ? null : new UiAction.Arm(ms);
    }
}

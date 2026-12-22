package com.aether.engine.ui.view.internal;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.SlotConfirmTracker;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewCondition;
import com.aether.engine.ui.view.core.ViewMathExpr;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Engine-internal {@link YamlCodec}-based parser compiling action scripts, mixed string/branch
 * lists, and all 22 atomic action verbs via an immutable dispatch table.
 */
public final class ViewActionParser {

    @FunctionalInterface
    private interface LineCompiler {
        @Nullable ViewAction compile(@Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag);
    }

    private static final Map<String, LineCompiler> COMPILERS = Map.ofEntries(
            Map.entry("player", ViewActionParser::compilePlayer),
            Map.entry("console", ViewActionParser::compileConsole),
            Map.entry("open", (src, arg, s, p, d) -> rejectSource(src, "open", s, p, d) ? null : ViewActionArgParsers.parseOpen(arg, s, p, d)),
            Map.entry("page", ViewActionArgParsers::parsePage),
            Map.entry("scroll", ViewActionArgParsers::parseScroll),
            Map.entry("layout", ViewActionParser::compileLayout),
            Map.entry("filter", ViewActionArgParsers::parseFilter),
            Map.entry("refresh", ViewActionParser::compileRefresh),
            Map.entry("back", ViewActionParser::compileBack),
            Map.entry("close", ViewActionParser::compileClose),
            Map.entry("prompt", (src, arg, s, p, d) -> rejectSource(src, "prompt", s, p, d) ? null : ViewFeedbackArgParsers.parsePrompt(arg, s, p, d)),
            Map.entry("confirm", (src, arg, s, p, d) -> rejectSource(src, "confirm", s, p, d) ? null : ViewFeedbackArgParsers.parseConfirm(arg, s, p, d)),
            Map.entry("arm", ViewActionParser::compileArm),
            Map.entry("set", ViewActionParser::compileSet),
            Map.entry("toggle", ViewActionParser::compileToggle),
            Map.entry("inc", (src, arg, s, p, d) -> rejectSource(src, "inc", s, p, d) ? null : ViewActionArgParsers.parseInc(arg, s, p, d)),
            Map.entry("delay", ViewActionParser::compileDelay),
            Map.entry("return", ViewActionParser::compileReturn),
            Map.entry("message", ViewActionParser::compileMessage),
            Map.entry("actionbar", ViewActionParser::compileActionBar),
            Map.entry("title", (src, arg, s, p, d) -> rejectSource(src, "title", s, p, d) ? null : ViewFeedbackArgParsers.parseTitle(arg, s, p, d)),
            Map.entry("sound", (src, arg, s, p, d) -> rejectSource(src, "sound", s, p, d) ? null : ViewFeedbackArgParsers.parseSound(arg, s, p, d))
    );

    public static final YamlCodec<ViewCondition> CONDITION_CODEC = YamlCodec.STRING.flatMap(
            (raw, node, diag) -> ViewCondition.parse(raw, node.span(), node.path(), diag)
    );

    public static final YamlCodec<ViewAction> ACTION_CODEC = (node, diag) -> switch (node) {
        case YamlNode.Scalar scalar -> compileLine(scalar.asString(), scalar.span(), scalar.path(), diag);
        case YamlNode.Mapping mapping -> decodeBranch(mapping, diag);
        case YamlNode.Seq seq -> {
            diag.error(seq.span(), seq.path(), "Nested action list is not allowed");
            yield null;
        }
    };

    public static final YamlCodec<List<ViewAction>> ACTION_LIST_CODEC = YamlCodec.listOf(ACTION_CODEC);

    private static final YamlCodec<ViewAction> BRANCH_CODEC = YamlCodec.lazy(() -> YamlCodec.record(
            CONDITION_CODEC.required("condition"),
            ACTION_LIST_CODEC.optional("actions", List.of()),
            ACTION_LIST_CODEC.optional("deny", List.of()),
            ViewAction.Branch::new
    ));

    private static @Nullable ViewAction decodeBranch(YamlNode.Mapping mapping, ConfigDiagnostics diag) {
        return BRANCH_CODEC.decode(mapping, diag);
    }

    public static final YamlCodec<ViewAction.Script> SCRIPT_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            ACTION_LIST_CODEC.map(ViewAction.Script::ofAll),
            YamlCodec.enumKeyMapOf(ViewAction.ClickTrigger.class, ACTION_LIST_CODEC).map(ViewAction.Script::ofTriggers)
    );

    private ViewActionParser() {}

    public static @Nullable Key parseSoundKeyOrNull(String raw) { return ViewFeedbackArgParsers.parseSoundKeyOrNull(raw); }

    static @Nullable ViewAction compileLine(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            diag.error(span, path, "Action string cannot be blank");
            return null;
        }
        int colon = trimmed.indexOf(':');
        String head = (colon < 0 ? trimmed : trimmed.substring(0, colon)).strip();
        String arg = colon < 0 ? "" : trimmed.substring(colon + 1).strip();
        int at = head.indexOf('@');
        String verb = (at > 0 ? head.substring(0, at) : head).toLowerCase(Locale.ROOT);
        String sourceId = (at > 0 && at + 1 < head.length()) ? head.substring(at + 1).strip() : null;
        LineCompiler compiler = COMPILERS.get(verb);
        if (compiler != null) return compiler.compile(sourceId, arg, span, path, diag);
        String hint = ConfigDiagnostics.closestMatch(verb, COMPILERS.keySet());
        diag.error(span, path, "Unknown menu action '" + verb + "'" + (hint != null ? ". Did you mean '" + hint + "'?" : ""));
        return null;
    }

    private static @Nullable ViewAction compilePlayer(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "player", s, p, d) || requireArg(arg, "player", s, p, d)) return null;
        return new ViewAction.PlayerCmd(CompiledRichText.compile(arg));
    }

    private static @Nullable ViewAction compileConsole(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "console", s, p, d) || requireArg(arg, "console", s, p, d)) return null;
        return new ViewAction.ConsoleCmd(CompiledRichText.compile(arg));
    }

    private static @Nullable ViewAction compileLayout(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "layout", s, p, d) || requireArg(arg, "layout", s, p, d)) return null;
        return new ViewAction.SwitchLayout(CompiledRichText.compile(arg));
    }

    private static @Nullable ViewAction compileRefresh(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "refresh", s, p, d)) return null;
        if (arg.isEmpty()) return ViewAction.Refresh.FULL;
        List<String> parts = ViewActionArgParsers.splitChar(arg, ',');
        char[] symbols = new char[parts.size()];
        for (int i = 0, n = parts.size(); i < n; i++) {
            String sym = parts.get(i).strip();
            if (sym.length() != 1) {
                d.error(s, p, "refresh symbol must be 1 char, got '" + sym + "'");
                return null;
            }
            symbols[i] = sym.charAt(0);
        }
        return new ViewAction.Refresh(symbols);
    }

    private static @Nullable ViewAction compileBack(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "back", s, p, d)) return null;
        if (arg.isEmpty()) return new ViewAction.Back(false);
        if ("silent".equalsIgnoreCase(arg)) return new ViewAction.Back(true);
        d.error(s, p, "back accepts no argument or 'silent', got '" + arg + "'");
        return null;
    }

    private static @Nullable ViewAction compileClose(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "close", s, p, d)) return null;
        if (arg.isEmpty()) return new ViewAction.Close(false);
        if ("silent".equalsIgnoreCase(arg)) return new ViewAction.Close(true);
        d.error(s, p, "close accepts no argument or 'silent', got '" + arg + "'");
        return null;
    }

    private static @Nullable ViewAction compileArm(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "arm", s, p, d)) return null;
        if (arg.isEmpty()) return new ViewAction.Arm(SlotConfirmTracker.DEFAULT_WINDOW_MS);
        if (!ViewCondition.isStrictInteger(arg)) {
            d.error(s, p, "arm expects milliseconds integer, got '" + arg + "'");
            return null;
        }
        long ms = Long.parseLong(arg);
        if (ms < 250L || ms > 30_000L) {
            d.error(s, p, "arm window must be in [250, 30000], got " + ms);
            return null;
        }
        return new ViewAction.Arm(ms);
    }

    private static @Nullable ViewAction compileSet(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "set", s, p, d) || requireArg(arg, "set", s, p, d)) return null;
        int sp = ViewActionArgParsers.indexOfWhitespace(arg, 0);
        String key = sp < 0 ? arg : arg.substring(0, sp);
        String val = sp < 0 ? "" : arg.substring(sp + 1).strip();
        if (val.startsWith("math(") && val.endsWith(")")) {
            String inner = val.substring(5, val.length() - 1).strip();
            try {
                return new ViewAction.SetVar(key, CompiledRichText.compile(val), ViewMathExpr.compileSafe(inner));
            } catch (IllegalArgumentException ex) {
                d.error(s, p, "Invalid math expression in set: " + ex.getMessage());
                return null;
            }
        }
        return new ViewAction.SetVar(key, CompiledRichText.compile(val));
    }

    private static @Nullable ViewAction compileToggle(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "toggle", s, p, d) || requireArg(arg, "toggle", s, p, d)) return null;
        if (ViewActionArgParsers.indexOfWhitespace(arg, 0) >= 0) {
            d.error(s, p, "toggle expects a single variable key");
            return null;
        }
        return new ViewAction.ToggleVar(arg);
    }

    private static @Nullable ViewAction compileDelay(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "delay", s, p, d) || requireArg(arg, "delay", s, p, d)) return null;
        if (!ViewCondition.isStrictInteger(arg)) {
            d.error(s, p, "delay expects tick integer, got '" + arg + "'");
            return null;
        }
        long ticks = Long.parseLong(arg);
        if (ticks < 1L || ticks > 200L) {
            d.error(s, p, "delay ticks must be in [1, 200], got " + ticks);
            return null;
        }
        return new ViewAction.Delay(ticks);
    }

    private static @Nullable ViewAction compileReturn(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "return", s, p, d)) return null;
        if (!arg.isEmpty()) {
            d.error(s, p, "return takes no arguments");
            return null;
        }
        return ViewAction.Return.INSTANCE;
    }

    private static @Nullable ViewAction compileMessage(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "message", s, p, d)) return null;
        return new ViewAction.Message(CompiledRichText.compile(arg));
    }

    private static @Nullable ViewAction compileActionBar(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "actionbar", s, p, d)) return null;
        return new ViewAction.ActionBar(CompiledRichText.compile(arg));
    }

    private static boolean rejectSource(@Nullable String src, String verb, SourceSpan s, String p, ConfigDiagnostics d) {
        if (src == null) return false;
        d.error(s, p, "Action '" + verb + "' does not support '@" + src + "' source qualifier");
        return true;
    }

    private static boolean requireArg(String arg, String verb, SourceSpan s, String p, ConfigDiagnostics d) {
        if (!arg.isEmpty()) return false;
        d.error(s, p, "Action '" + verb + "' requires an argument");
        return true;
    }
}

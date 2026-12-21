package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.engine.text.CompiledRichText;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Declarative {@link YamlCodec}-based parser compiling action scripts, mixed string/branch lists,
 * and all 21 atomic action verbs via an immutable dispatch table.
 */
final class MenuActionParser {

    @FunctionalInterface
    private interface LineCompiler {
        @Nullable MenuAction compile(@Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag);
    }

    private static final Map<String, LineCompiler> COMPILERS = Map.ofEntries(
            Map.entry("player", MenuActionParser::compilePlayer),
            Map.entry("console", MenuActionParser::compileConsole),
            Map.entry("open", (src, arg, s, p, d) -> rejectSource(src, "open", s, p, d) ? null : MenuActionArgParsers.parseOpen(arg, s, p, d)),
            Map.entry("page", MenuActionArgParsers::parsePage),
            Map.entry("layout", MenuActionParser::compileLayout),
            Map.entry("filter", MenuActionArgParsers::parseFilter),
            Map.entry("refresh", MenuActionParser::compileRefresh),
            Map.entry("back", MenuActionParser::compileBack),
            Map.entry("close", MenuActionParser::compileClose),
            Map.entry("prompt", (src, arg, s, p, d) -> rejectSource(src, "prompt", s, p, d) ? null : MenuActionArgParsers.parsePrompt(arg, s, p, d)),
            Map.entry("confirm", (src, arg, s, p, d) -> rejectSource(src, "confirm", s, p, d) ? null : MenuActionArgParsers.parseConfirm(arg, s, p, d)),
            Map.entry("arm", MenuActionParser::compileArm),
            Map.entry("set", MenuActionParser::compileSet),
            Map.entry("toggle", MenuActionParser::compileToggle),
            Map.entry("inc", (src, arg, s, p, d) -> rejectSource(src, "inc", s, p, d) ? null : MenuActionArgParsers.parseInc(arg, s, p, d)),
            Map.entry("delay", MenuActionParser::compileDelay),
            Map.entry("return", MenuActionParser::compileReturn),
            Map.entry("message", MenuActionParser::compileMessage),
            Map.entry("actionbar", MenuActionParser::compileActionBar),
            Map.entry("title", (src, arg, s, p, d) -> rejectSource(src, "title", s, p, d) ? null : MenuActionArgParsers.parseTitle(arg, s, p, d)),
            Map.entry("sound", (src, arg, s, p, d) -> rejectSource(src, "sound", s, p, d) ? null : MenuActionArgParsers.parseSound(arg, s, p, d))
    );

    static final YamlCodec<MenuCondition> CONDITION_CODEC = YamlCodec.STRING.flatMap(
            (raw, node, diag) -> MenuConditionParser.parse(raw, node.span(), node.path(), diag)
    );

    static final YamlCodec<MenuAction> ACTION_CODEC = (node, diag) -> switch (node) {
        case YamlNode.Scalar scalar -> compileLine(scalar.asString(), scalar.span(), scalar.path(), diag);
        case YamlNode.Mapping mapping -> decodeBranch(mapping, diag);
        case YamlNode.Seq seq -> {
            diag.error(seq.span(), seq.path(), "Nested action list is not allowed");
            yield null;
        }
    };

    static final YamlCodec<List<MenuAction>> ACTION_LIST_CODEC = YamlCodec.listOf(ACTION_CODEC);

    private static final YamlCodec<MenuAction> BRANCH_CODEC = YamlCodec.lazy(() -> YamlCodec.record(
            CONDITION_CODEC.required("condition"),
            ACTION_LIST_CODEC.optional("actions", List.of()),
            ACTION_LIST_CODEC.optional("deny", List.of()),
            MenuAction.Branch::new
    ));

    private static @Nullable MenuAction decodeBranch(YamlNode.Mapping mapping, ConfigDiagnostics diag) {
        return BRANCH_CODEC.decode(mapping, diag);
    }

    static final YamlCodec<MenuAction.Script> SCRIPT_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            ACTION_LIST_CODEC.map(MenuAction.Script::ofAll),
            YamlCodec.enumKeyMapOf(MenuAction.ClickTrigger.class, ACTION_LIST_CODEC).map(MenuAction.Script::ofTriggers)
    );

    private MenuActionParser() {}

    static @Nullable MenuAction compileLine(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) { diag.error(span, path, "Action string cannot be blank"); return null; }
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

    private static @Nullable MenuAction compilePlayer(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "player", s, p, d) || requireArg(arg, "player", s, p, d)) return null;
        return new MenuAction.PlayerCmd(CompiledRichText.compile(arg));
    }

    private static @Nullable MenuAction compileConsole(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "console", s, p, d) || requireArg(arg, "console", s, p, d)) return null;
        return new MenuAction.ConsoleCmd(CompiledRichText.compile(arg));
    }

    private static @Nullable MenuAction compileLayout(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "layout", s, p, d) || requireArg(arg, "layout", s, p, d)) return null;
        return new MenuAction.SwitchLayout(CompiledRichText.compile(arg));
    }

    private static @Nullable MenuAction compileRefresh(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "refresh", s, p, d)) return null;
        if (arg.isEmpty()) return MenuAction.Refresh.FULL;
        List<String> parts = MenuActionArgParsers.splitChar(arg, ',');
        char[] symbols = new char[parts.size()];
        for (int i = 0, n = parts.size(); i < n; i++) {
            String sym = parts.get(i).strip();
            if (sym.length() != 1) { d.error(s, p, "refresh symbol must be 1 char, got '" + sym + "'"); return null; }
            symbols[i] = sym.charAt(0);
        }
        return new MenuAction.Refresh(symbols);
    }

    private static @Nullable MenuAction compileBack(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "back", s, p, d)) return null;
        if (arg.isEmpty()) return new MenuAction.Back(false);
        if ("silent".equalsIgnoreCase(arg)) return new MenuAction.Back(true);
        d.error(s, p, "back accepts no argument or 'silent', got '" + arg + "'");
        return null;
    }

    private static @Nullable MenuAction compileClose(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "close", s, p, d)) return null;
        if (arg.isEmpty()) return new MenuAction.Close(false);
        if ("silent".equalsIgnoreCase(arg)) return new MenuAction.Close(true);
        d.error(s, p, "close accepts no argument or 'silent', got '" + arg + "'");
        return null;
    }

    private static @Nullable MenuAction compileArm(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "arm", s, p, d)) return null;
        if (arg.isEmpty()) return new MenuAction.Arm(SlotConfirmTracker.DEFAULT_WINDOW_MS);
        if (!MenuCondition.isStrictInteger(arg)) { d.error(s, p, "arm expects milliseconds integer, got '" + arg + "'"); return null; }
        long ms = Long.parseLong(arg);
        if (ms < 250L || ms > 30_000L) { d.error(s, p, "arm window must be in [250, 30000], got " + ms); return null; }
        return new MenuAction.Arm(ms);
    }

    private static @Nullable MenuAction compileSet(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "set", s, p, d) || requireArg(arg, "set", s, p, d)) return null;
        int sp = MenuActionArgParsers.indexOfWhitespace(arg, 0);
        String key = sp < 0 ? arg : arg.substring(0, sp);
        String val = sp < 0 ? "" : arg.substring(sp + 1).strip();
        return new MenuAction.SetVar(key, CompiledRichText.compile(val));
    }

    private static @Nullable MenuAction compileToggle(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "toggle", s, p, d) || requireArg(arg, "toggle", s, p, d)) return null;
        if (MenuActionArgParsers.indexOfWhitespace(arg, 0) >= 0) { d.error(s, p, "toggle expects a single variable key"); return null; }
        return new MenuAction.ToggleVar(arg);
    }

    private static @Nullable MenuAction compileDelay(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "delay", s, p, d) || requireArg(arg, "delay", s, p, d)) return null;
        if (!MenuCondition.isStrictInteger(arg)) { d.error(s, p, "delay expects tick integer, got '" + arg + "'"); return null; }
        long ticks = Long.parseLong(arg);
        if (ticks < 1L || ticks > 200L) { d.error(s, p, "delay ticks must be in [1, 200], got " + ticks); return null; }
        return new MenuAction.Delay(ticks);
    }

    private static @Nullable MenuAction compileReturn(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "return", s, p, d)) return null;
        if (!arg.isEmpty()) { d.error(s, p, "return takes no arguments"); return null; }
        return MenuAction.Return.INSTANCE;
    }

    private static @Nullable MenuAction compileMessage(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "message", s, p, d)) return null;
        return new MenuAction.Message(CompiledRichText.compile(arg));
    }

    private static @Nullable MenuAction compileActionBar(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "actionbar", s, p, d)) return null;
        return new MenuAction.ActionBar(CompiledRichText.compile(arg));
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

package com.aether.core.execution;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure Java {@link YamlCodec}-based parser compiling scalar action verbs, conditional
 * {@code condition}/{@code actions}/{@code deny} branches, and {@code when}/{@code switch}
 * multi-way dispatch mappings into {@link ActionProgram}s.
 */
@ThreadSafe
public final class ActionParser {

    /** Compiler callback registered for internal UI action verbs. */
    @FunctionalInterface
    public interface VerbCompiler {
        @Nullable ActionNode compile(
                @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
        );
    }

    private static final Map<String, VerbCompiler> CORE_VERBS = Map.ofEntries(
            Map.entry("player", ActionParser::compilePlayer),
            Map.entry("console", ActionParser::compileConsole),
            Map.entry("set", ActionParser::compileSet),
            Map.entry("toggle", ActionParser::compileToggle),
            Map.entry("inc", (src, arg, s, p, d) -> rejectSource(src, "inc", s, p, d) ? null : ActionArgParsers.parseInc(arg, s, p, d)),
            Map.entry("delay", ActionParser::compileDelay),
            Map.entry("return", ActionParser::compileReturn),
            Map.entry("message", ActionParser::compileMessage),
            Map.entry("actionbar", ActionParser::compileActionBar),
            Map.entry("title", (src, arg, s, p, d) -> rejectSource(src, "title", s, p, d) ? null : ActionArgParsers.parseTitle(arg, s, p, d)),
            Map.entry("sound", (src, arg, s, p, d) -> rejectSource(src, "sound", s, p, d) ? null : ActionArgParsers.parseSound(arg, s, p, d))
    );

    private static final ActionParser CORE = new ActionParser(CORE_VERBS, null);

    private final Map<String, VerbCompiler> verbs;
    private final YamlCodec<ConditionExpr> conditionCodec;
    private final YamlCodec<ActionNode> nodeCodec;
    private final YamlCodec<ActionProgram> programCodec;
    private final YamlCodec<ActionNode> branchCodec;

    private ActionParser(Map<String, VerbCompiler> verbs, @Nullable AetherRegistry<ConditionType> conditions) {
        this.verbs = Map.copyOf(verbs);
        this.conditionCodec = ConditionExpr.codec(conditions);
        this.nodeCodec = this::decodeNode;
        this.programCodec = YamlCodec.listOf(this.nodeCodec).map(ActionProgram::of);
        this.branchCodec = YamlCodec.lazy(() -> YamlCodec.record(
                this.conditionCodec.required("condition"),
                this.programCodec.optional("actions", ActionProgram.EMPTY),
                this.programCodec.optional("deny", ActionProgram.EMPTY),
                ActionNode.Branch::new
        ));
    }

    public static ActionParser core() {
        return CORE;
    }

    public static ActionParser withExtensions(
            Map<String, VerbCompiler> extraVerbs, @Nullable AetherRegistry<ConditionType> conditions
    ) {
        Objects.requireNonNull(extraVerbs, "extraVerbs");
        Map<String, VerbCompiler> merged = new LinkedHashMap<>(CORE_VERBS);
        for (var entry : extraVerbs.entrySet()) {
            String verb = entry.getKey().strip().toLowerCase(Locale.ROOT);
            if (merged.containsKey(verb)) {
                throw new IllegalArgumentException("Duplicate action verb: " + verb);
            }
            merged.put(verb, Objects.requireNonNull(entry.getValue(), "compiler"));
        }
        return new ActionParser(merged, conditions);
    }

    public YamlCodec<ConditionExpr> conditionCodec() { return conditionCodec; }
    public YamlCodec<ActionNode> nodeCodec() { return nodeCodec; }
    public YamlCodec<ActionProgram> programCodec() { return programCodec; }

    public static @Nullable AssetKey parseSoundKeyOrNull(String raw) { return ActionArgParsers.parseSoundKeyOrNull(raw); }
    public static String sanitizeCmd(String raw) { return ActionArgParsers.sanitizeCmd(raw); }
    public static float parseFloat(String raw, float fallback) { return ActionArgParsers.parseFloat(raw, fallback); }
    public static List<String> splitChar(String s, char delim) { return ActionArgParsers.splitChar(s, delim); }
    public static List<String> splitWhitespace(String s) { return ActionArgParsers.splitWhitespace(s); }
    public static int indexOfWhitespace(String s, int from) { return ActionArgParsers.indexOfWhitespace(s, from); }

    private @Nullable ActionNode decodeNode(YamlNode node, ConfigDiagnostics diag) {
        return switch (node) {
            case YamlNode.Scalar scalar -> compileLine(scalar.asString(), scalar.span(), scalar.path(), diag);
            case YamlNode.Mapping mapping -> decodeMapping(mapping, diag);
            case YamlNode.Seq seq -> {
                diag.error(seq.span(), seq.path(), "Nested action list is not allowed");
                yield null;
            }
        };
    }

    private @Nullable ActionNode decodeMapping(YamlNode.Mapping mapping, ConfigDiagnostics diag) {
        var entries = mapping.entries();
        boolean hasCondition = entries.containsKey("condition");
        boolean hasWhen = entries.containsKey("when");
        boolean hasSwitch = entries.containsKey("switch");
        if (hasWhen && hasSwitch) {
            diag.error(mapping.span(), mapping.path(), "Use either 'when' or 'switch', not both");
            return null;
        }
        if (hasCondition && (hasWhen || hasSwitch)) {
            diag.error(mapping.span(), mapping.path(), "Cannot combine 'condition' with 'when'/'switch' in the same block");
            return null;
        }
        if (hasWhen || hasSwitch) {
            return decodeSwitch(mapping, hasWhen ? "when" : "switch", diag);
        }
        return branchCodec.decode(mapping, diag);
    }

    private @Nullable ActionNode decodeSwitch(YamlNode.Mapping mapping, String sourceKey, ConfigDiagnostics diag) {
        return mapping.read(diag, r -> {
            String rawSource = r.req(sourceKey, YamlCodec.NON_BLANK_STRING);
            YamlNode casesNode = r.node("cases");
            if (!(casesNode instanceof YamlNode.Mapping casesMap) || casesMap.isEmpty()) {
                diag.error(mapping.span(), mapping.path() + ".cases", "when/switch requires a non-empty 'cases' mapping");
                return null;
            }
            Map<String, ActionProgram> compiledCases = compileSwitchCases(casesMap, diag);
            boolean hasDefault = r.has("default");
            boolean hasFallback = r.has("fallback");
            if (hasDefault && hasFallback) {
                diag.error(mapping.span(), mapping.path(), "Use either 'default' or 'fallback' in when/switch, not both");
                return null;
            }
            ActionProgram fallback = hasDefault
                    ? r.optNullable("default", programCodec)
                    : r.optNullable("fallback", programCodec);
            if (rawSource == null || r.hasErrors() || compiledCases.isEmpty()) {
                return null;
            }
            return new ActionNode.Switch(CompiledText.compile(rawSource), compiledCases, fallback);
        });
    }

    private Map<String, ActionProgram> compileSwitchCases(YamlNode.Mapping casesMap, ConfigDiagnostics diag) {
        Map<String, ActionProgram> compiled = new LinkedHashMap<>();
        for (var entry : casesMap.entries().entrySet()) {
            ActionProgram program = programCodec.decode(entry.getValue(), diag);
            if (program == null) {
                continue;
            }
            for (String segment : splitChar(entry.getKey(), ',')) {
                String caseKey = segment.strip();
                if (caseKey.isEmpty()) {
                    diag.error(entry.getValue().span(), entry.getValue().path(), "Empty case key in when/switch");
                    continue;
                }
                if (compiled.putIfAbsent(caseKey, program) != null) {
                    diag.error(entry.getValue().span(), entry.getValue().path(),
                            "Duplicate when/switch case key '" + caseKey + "'");
                }
            }
        }
        return compiled;
    }

    private @Nullable ActionNode compileLine(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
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
        VerbCompiler compiler = verbs.get(verb);
        if (compiler != null) {
            return compiler.compile(sourceId, arg, span, path, diag);
        }
        String hint = ConfigDiagnostics.closestMatch(verb, verbs.keySet());
        diag.error(span, path, "Unknown action '" + verb + "'" + (hint != null ? ". Did you mean '" + hint + "'?" : ""));
        return null;
    }

    private static @Nullable ActionNode compilePlayer(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "player", s, p, d) || requireArg(arg, "player", s, p, d)) {
            return null;
        }
        return new ActionNode.PlayerCmd(CompiledText.compile(arg));
    }

    private static @Nullable ActionNode compileConsole(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "console", s, p, d) || requireArg(arg, "console", s, p, d)) {
            return null;
        }
        return new ActionNode.ConsoleCmd(CompiledText.compile(arg));
    }

    private static @Nullable ActionNode compileSet(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "set", s, p, d) || requireArg(arg, "set", s, p, d)) {
            return null;
        }
        int sp = indexOfWhitespace(arg, 0);
        String key = sp < 0 ? arg : arg.substring(0, sp);
        String val = sp < 0 ? "" : arg.substring(sp + 1).strip();
        if (val.startsWith("math(") && val.endsWith(")")) {
            String inner = val.substring(5, val.length() - 1).strip();
            try {
                return new ActionNode.SetVar(key, CompiledText.compile(val), CompiledMathExpr.compileSafe(inner));
            } catch (IllegalArgumentException ex) {
                d.error(s, p, "Invalid math expression in set: " + ex.getMessage());
                return null;
            }
        }
        return new ActionNode.SetVar(key, CompiledText.compile(val));
    }

    private static @Nullable ActionNode compileToggle(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "toggle", s, p, d) || requireArg(arg, "toggle", s, p, d)) {
            return null;
        }
        if (indexOfWhitespace(arg, 0) >= 0) {
            d.error(s, p, "toggle expects a single variable key");
            return null;
        }
        return new ActionNode.ToggleVar(arg);
    }

    private static @Nullable ActionNode compileDelay(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "delay", s, p, d) || requireArg(arg, "delay", s, p, d)) {
            return null;
        }
        if (!ConditionExpr.isStrictInteger(arg)) {
            d.error(s, p, "delay expects tick integer, got '" + arg + "'");
            return null;
        }
        long ticks = Long.parseLong(arg);
        if (ticks < 1L || ticks > 200L) {
            d.error(s, p, "delay ticks must be in [1, 200], got " + ticks);
            return null;
        }
        return new ActionNode.Delay(ticks);
    }

    private static @Nullable ActionNode compileReturn(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rejectSource(src, "return", s, p, d)) {
            return null;
        }
        if (!arg.isEmpty()) {
            d.error(s, p, "return takes no arguments");
            return null;
        }
        return ActionNode.Return.INSTANCE;
    }

    private static @Nullable ActionNode compileMessage(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        return rejectSource(src, "message", s, p, d) ? null : new ActionNode.Message(CompiledText.compile(arg));
    }

    private static @Nullable ActionNode compileActionBar(@Nullable String src, String arg, SourceSpan s, String p, ConfigDiagnostics d) {
        return rejectSource(src, "actionbar", s, p, d) ? null : new ActionNode.ActionBar(CompiledText.compile(arg));
    }

    private static boolean rejectSource(@Nullable String src, String verb, SourceSpan s, String p, ConfigDiagnostics d) {
        if (src == null) {
            return false;
        }
        d.error(s, p, "Action '" + verb + "' does not support '@" + src + "' source qualifier");
        return true;
    }

    private static boolean requireArg(String arg, String verb, SourceSpan s, String p, ConfigDiagnostics d) {
        if (!arg.isEmpty()) {
            return false;
        }
        d.error(s, p, "Action '" + verb + "' requires an argument");
        return true;
    }
}

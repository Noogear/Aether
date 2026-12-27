package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ConditionExpr;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.text.CompiledRichText;
import org.bukkit.Material;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.BooleanInputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.InputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.ItemBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.MultilineSpec;
import com.aether.engine.ui.view.dialog.DialogElements.NumberRangeInputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.OptionSpec;
import com.aether.engine.ui.view.dialog.DialogElements.PlainMessageDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.SingleOptionInputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.TextInputDisplay;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.aether.engine.ui.view.internal.ViewParseSupport.EMPTY_TEXT;
import static com.aether.engine.ui.view.internal.ViewParseSupport.PARAM_TEXT;
import static com.aether.engine.ui.view.internal.ViewParseSupport.TEXT_LINES;

/**
 * Package-private {@link YamlCodec} definitions and {@link AetherRegistry} tables for native
 * MC 26.3 Dialog bodies, inputs, button displays, and wire keys.
 */
final class DialogElementsCodec {

    private static final ItemSpec IMPLICIT_OVERLAY_ITEM = new ItemSpec(
            Material.PAPER, null, 1, false, false, ItemSpec.TextPart.EMPTY, Map.of(), List.of()
    );

    private static final YamlItemParser.ParseOptions SOURCE_ITEM_OPTIONS =
            new YamlItemParser.ParseOptions(null, Set.of(), true, false);

    static final YamlCodec<PlainMessageDisplay> PLAIN_MESSAGE_CODEC = YamlCodec.record(
            TEXT_LINES.required("contents"),
            YamlCodec.intRange(1, 1024).optional("width", DialogTemplate.DEFAULT_TEXT_WIDTH),
            TEXT_LINES.optional("tooltip", List.of()),
            PlainMessageDisplay::new
    );

    private static final YamlCodec<PlainMessageDisplay> DESCRIPTION_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Mapping,
            PLAIN_MESSAGE_CODEC,
            TEXT_LINES.map(lines -> new PlainMessageDisplay(lines, DialogTemplate.DEFAULT_TEXT_WIDTH, List.of()))
    );

    private static final YamlCodec<ItemBodyDisplay> ITEM_BODY_CODEC = YamlCodec.record(
            YamlItemParser.codec().required("item"),
            DESCRIPTION_CODEC.optionalNullable("description"),
            YamlCodec.BOOL.optional("show-decorations", true),
            YamlCodec.BOOL.optional("show-tooltip", true),
            YamlCodec.intRange(1, 256).optional("width", DialogTemplate.DEFAULT_ITEM_SIZE),
            YamlCodec.intRange(1, 256).optional("height", DialogTemplate.DEFAULT_ITEM_SIZE),
            TEXT_LINES.optional("tooltip", List.of()),
            ItemBodyDisplay::new
    );

    private static final YamlCodec<ItemBodyDisplay> SOURCE_ITEM_BODY_CODEC = YamlCodec.record(
            YamlItemParser.codec(SOURCE_ITEM_OPTIONS).optional("item", IMPLICIT_OVERLAY_ITEM),
            DESCRIPTION_CODEC.optionalNullable("description"),
            YamlCodec.BOOL.optional("show-decorations", true),
            YamlCodec.BOOL.optional("show-tooltip", true),
            YamlCodec.intRange(1, 256).optional("width", DialogTemplate.DEFAULT_ITEM_SIZE),
            YamlCodec.intRange(1, 256).optional("height", DialogTemplate.DEFAULT_ITEM_SIZE),
            TEXT_LINES.optional("tooltip", List.of()),
            ItemBodyDisplay::new
    );

    private static final YamlCodec<MultilineSpec> MULTILINE_CODEC = YamlCodec.record(
            YamlCodec.intRange(1, Integer.MAX_VALUE).optionalNullable("max-lines"),
            YamlCodec.intRange(1, 512).optionalNullable("height"),
            MultilineSpec::new
    );

    private static final YamlCodec<TextInputDisplay> TEXT_INPUT_CODEC = YamlCodec.record(
            PARAM_TEXT.required("label"),
            YamlCodec.intRange(1, 1024).optional("width", DialogTemplate.DEFAULT_TEXT_WIDTH),
            YamlCodec.BOOL.optional("label-visible", true),
            PARAM_TEXT.optional("initial", EMPTY_TEXT),
            YamlCodec.intRange(1, 32_767).optional("max-length", DialogTemplate.DEFAULT_TEXT_MAX_LENGTH),
            MULTILINE_CODEC.optionalNullable("multiline"),
            TextInputDisplay::new
    ).flatMap(DialogElementsCodec::validateTextInput);

    private static final YamlCodec<BooleanInputDisplay> BOOLEAN_INPUT_CODEC = YamlCodec.record(
            PARAM_TEXT.required("label"),
            PARAM_TEXT.optional("initial", CompiledRichText.compile("false")),
            YamlCodec.STRING.optional("on-true", "true"),
            YamlCodec.STRING.optional("on-false", "false"),
            BooleanInputDisplay::new
    );

    private static final YamlCodec<NumberRangeInputDisplay> NUMBER_RANGE_CODEC = YamlCodec.record(
            PARAM_TEXT.required("label"),
            PARAM_TEXT.required("start"),
            PARAM_TEXT.required("end"),
            YamlCodec.intRange(1, 1024).optional("width", DialogTemplate.DEFAULT_TEXT_WIDTH),
            YamlCodec.NON_BLANK_STRING.optional("label-format", "options.generic_value"),
            PARAM_TEXT.optionalNullable("initial"),
            PARAM_TEXT.optionalNullable("step"),
            NumberRangeInputDisplay::new
    ).flatMap(DialogElementsCodec::validateNumberRange);

    private static final YamlCodec<OptionSpec> OPTION_ENTRY_CODEC = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.required("id"),
            PARAM_TEXT.optionalNullable("display"),
            YamlCodec.BOOL.optional("initial", false),
            OptionSpec::new
    );

    private static final YamlCodec<List<OptionSpec>> OPTION_LIST_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Seq,
            YamlCodec.listOf(YamlCodec.either(
                    n -> n instanceof YamlNode.Scalar,
                    YamlCodec.NON_BLANK_STRING.map(id -> new OptionSpec(id, null, false)),
                    OPTION_ENTRY_CODEC
            )),
            YamlCodec.mapOf(PARAM_TEXT).map(DialogElementsCodec::optionsFromMap)
    );

    private static final YamlCodec<SingleOptionInputDisplay> SINGLE_OPTION_CODEC = YamlCodec.record(
            PARAM_TEXT.required("label"),
            OPTION_LIST_CODEC.optional("options", List.of()),
            YamlCodec.intRange(1, 1024).optional("width", DialogTemplate.DEFAULT_TEXT_WIDTH),
            YamlCodec.BOOL.optional("label-visible", true),
            SingleOptionInputDisplay::new
    ).flatMap(DialogElementsCodec::validateSingleOption);

    static final AetherRegistry<YamlCodec<? extends BodyDisplay>> BODY_CODECS = registerBodies();
    static final AetherRegistry<YamlCodec<? extends InputDisplay>> INPUT_CODECS = registerInputs();

    static final YamlCodec<ButtonDisplay> BUTTON_DISPLAY_CODEC = YamlCodec.record(
            PARAM_TEXT.required("label"),
            TEXT_LINES.optional("tooltip", List.of()),
            YamlCodec.intRange(1, 1024).optional("width", DialogTemplate.DEFAULT_BUTTON_WIDTH),
            ButtonDisplay::new
    );

    private DialogElementsCodec() {}

    static @Nullable YamlCodec<? extends BodyDisplay> findBodyCodec(String rawType, boolean hasSource) {
        if (hasSource && "item".equals(YamlCodec.normalizeKey(rawType))) {
            return SOURCE_ITEM_BODY_CODEC;
        }
        return YamlCodec.findAdaptive(BODY_CODECS, rawType);
    }

    static Registration registerBodyCodec(
            String id, YamlCodec<? extends BodyDisplay> codec, String owner, List<String> aliases
    ) {
        return BODY_CODECS.register(id, codec, owner, AetherRegistry.DEFAULT_PRIORITY, aliases);
    }

    static @Nullable YamlCodec<? extends InputDisplay> findInputCodec(String rawType) {
        return YamlCodec.findAdaptive(INPUT_CODECS, rawType);
    }

    static @Nullable String normalizeWireKey(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            diag.error(span, path, "Dialog input key cannot be blank");
            return null;
        }
        StringBuilder out = new StringBuilder(trimmed.length());
        for (int i = 0, n = trimmed.length(); i < n; i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') out.append(c);
            else if (c >= 'A' && c <= 'Z') out.append((char) (c + ('a' - 'A')));
            else if (c == '-') out.append('_');
            else {
                diag.error(span, path, "Dialog input key '" + raw + "' must contain only ASCII letters, digits, '-' or '_'");
                return null;
            }
        }
        return out.toString();
    }

    private static AetherRegistry<YamlCodec<? extends BodyDisplay>> registerBodies() {
        AetherRegistry<YamlCodec<? extends BodyDisplay>> reg = new AetherRegistry<>(DialogTemplate.BODY_CODEC_KEY);
        reg.register("plain_message", PLAIN_MESSAGE_CODEC, "aether", AetherRegistry.DEFAULT_PRIORITY, List.of("text"));
        reg.register("item", ITEM_BODY_CODEC, "aether", AetherRegistry.DEFAULT_PRIORITY, List.of());
        return reg;
    }

    private static AetherRegistry<YamlCodec<? extends InputDisplay>> registerInputs() {
        AetherRegistry<YamlCodec<? extends InputDisplay>> reg = new AetherRegistry<>(DialogTemplate.INPUT_CODEC_KEY);
        reg.register("text", TEXT_INPUT_CODEC, "aether", AetherRegistry.DEFAULT_PRIORITY, List.of());
        reg.register("boolean", BOOLEAN_INPUT_CODEC, "aether", AetherRegistry.DEFAULT_PRIORITY, List.of("toggle"));
        reg.register("number_range", NUMBER_RANGE_CODEC, "aether", AetherRegistry.DEFAULT_PRIORITY, List.of("slider"));
        reg.register("single_option", SINGLE_OPTION_CODEC, "aether", AetherRegistry.DEFAULT_PRIORITY, List.of("select"));
        return reg;
    }

    private static @Nullable TextInputDisplay validateTextInput(
            TextInputDisplay val, YamlNode node, ConfigDiagnostics diag
    ) {
        if (val.initial().isStatic() && val.initial().raw().length() > val.maxLength()) {
            diag.error(node.span(), node.path(), "Default text length exceeds max_length (" + val.maxLength() + ")");
            return null;
        }
        return val;
    }

    private static @Nullable NumberRangeInputDisplay validateNumberRange(
            NumberRangeInputDisplay val, YamlNode node, ConfigDiagnostics diag
    ) {
        Double start = parseStaticFinite(val.start(), "start", node, diag);
        Double end = parseStaticFinite(val.end(), "end", node, diag);
        if ((val.start().isStatic() && start == null) || (val.end().isStatic() && end == null)) return null;
        if (start != null && end != null && start >= end) {
            diag.error(node.span(), node.path(), "number_range start (" + start + ") must be less than end (" + end + ")");
            return null;
        }
        return validateStep(val.step(), node, diag) ? val : null;
    }

    private static @Nullable Double parseStaticFinite(
            CompiledRichText text, String field, YamlNode node, ConfigDiagnostics diag
    ) {
        if (!text.isStatic()) return null;
        Double parsed = ConditionExpr.parseFiniteDouble(text.raw().strip());
        if (parsed == null) {
            diag.error(node.span(), node.path(), "Invalid finite number for number_range " + field + ": '" + text.raw() + "'");
        }
        return parsed;
    }

    private static boolean validateStep(@Nullable CompiledRichText stepText, YamlNode node, ConfigDiagnostics diag) {
        if (stepText == null || !stepText.isStatic()) return true;
        Double step = ConditionExpr.parseFiniteDouble(stepText.raw().strip());
        if (step != null && step > 0.0D) return true;
        diag.error(node.span(), node.path(), "number_range step must be positive: '" + stepText.raw() + "'");
        return false;
    }

    private static @Nullable SingleOptionInputDisplay validateSingleOption(
            SingleOptionInputDisplay val, YamlNode node, ConfigDiagnostics diag
    ) {
        Set<String> seen = new HashSet<>();
        int initials = 0;
        for (OptionSpec opt : val.options()) {
            if (!seen.add(opt.id())) {
                diag.error(node.span(), node.path(), "Duplicate single_option id '" + opt.id() + "'");
                return null;
            }
            if (opt.initial()) initials++;
        }
        if (initials > 1) {
            diag.error(node.span(), node.path(), "single_option allows at most one initial option");
            return null;
        }
        return val;
    }

    private static List<OptionSpec> optionsFromMap(Map<String, CompiledRichText> map) {
        List<OptionSpec> out = new ArrayList<>(map.size());
        for (var e : map.entrySet()) out.add(new OptionSpec(e.getKey(), e.getValue(), false));
        return out;
    }
}

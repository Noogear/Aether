package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.engine.text.CompiledRichText;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Package-private shared declarative YAML parsing primitives reused by both Chest
 * ({@link MenuTemplateParser}) and Paper Dialog ({@link DialogTemplateParser} / {@link DialogRuleParser})
 * so both view types share one unified base-plus-override inheritance combinator and title resolver.
 */
final class ViewParseSupport {

    static final CompiledRichText EMPTY_TEXT = CompiledRichText.compile("");
    static final YamlCodec<CompiledRichText> PARAM_TEXT = YamlCodec.STRING.map(CompiledRichText::compile);

    static final YamlCodec<List<CompiledRichText>> TEXT_LINES = YamlCodec.either(
            node -> node instanceof YamlNode.Scalar,
            PARAM_TEXT.map(List::of),
            YamlCodec.listOf(PARAM_TEXT)
    );

    static final YamlCodec<Map<String, CompiledRichText>> TITLES_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Scalar,
            PARAM_TEXT.map(single -> Map.of(MenuTemplate.WILDCARD_TITLE_KEY, single)),
            YamlCodec.mapOf(PARAM_TEXT)
    );

    private ViewParseSupport() {}

    static CompiledRichText resolveTitle(
            Map<String, CompiledRichText> titles, String layoutId, String defaultLayoutId
    ) {
        CompiledRichText exact = titles.get(layoutId);
        if (exact != null) return exact;
        CompiledRichText wildcard = titles.get(MenuTemplate.WILDCARD_TITLE_KEY);
        if (wildcard != null) return wildcard;
        CompiledRichText def = titles.get(defaultLayoutId);
        return def != null ? def : titles.values().iterator().next();
    }

    static <T> T decodeOpt(YamlNode.Mapping map, String key, YamlCodec<T> codec, T def, ConfigDiagnostics diag) {
        YamlNode child = map.childAdaptive(key);
        if (child == null) return def;
        T decoded = codec.decode(child, diag);
        return decoded != null ? decoded : def;
    }

    static <T> @Nullable T decodeOptNullable(YamlNode.Mapping map, String key, YamlCodec<T> codec, ConfigDiagnostics diag) {
        YamlNode child = map.childAdaptive(key);
        return child == null ? null : codec.decode(child, diag);
    }

    static YamlNode.@Nullable Mapping asOptMap(@Nullable YamlNode node, String field, ConfigDiagnostics diag) {
        if (node == null) return null;
        if (node instanceof YamlNode.Mapping m) return m;
        diag.error(node.span(), node.path(), "Expected YAML mapping for '" + field + "'");
        return null;
    }

    static YamlNode.@Nullable Seq asOptSeq(@Nullable YamlNode node, String field, ConfigDiagnostics diag) {
        if (node == null) return null;
        if (node instanceof YamlNode.Seq s) return s;
        diag.error(node.span(), node.path(), "Expected YAML list for '" + field + "'");
        return null;
    }

    static YamlNode.@Nullable Mapping overlayMaps(
            YamlNode.@Nullable Mapping base, YamlNode.@Nullable Mapping override
    ) {
        if (base != null && override != null) return base.overlay(override);
        return override != null ? override : base;
    }

    static boolean requireBaseOrBranches(
            YamlNode.Mapping map, YamlNode.@Nullable Mapping baseDisplay, YamlNode.@Nullable Seq branchSeq,
            String msg, ConfigDiagnostics diag
    ) {
        if (baseDisplay != null || (branchSeq != null && !branchSeq.isEmpty())) return true;
        diag.error(map.span(), map.path(), msg);
        return false;
    }

    static <B> boolean collectBranches(
            YamlNode.@Nullable Seq seq, Function<YamlNode, @Nullable B> decoder,
            Function<B, MenuCondition> condOf, List<B> out
    ) {
        if (seq == null) return false;
        boolean unconditional = false;
        for (int i = 0, n = seq.size(); i < n; i++) {
            B branch = decoder.apply(seq.get(i));
            if (branch == null) continue;
            out.add(branch);
            if (condOf.apply(branch) instanceof MenuCondition.Const c && c.value()) unconditional = true;
        }
        return unconditional;
    }
}

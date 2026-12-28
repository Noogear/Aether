package com.aether.engine.text;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.text.CompiledPlaceholderTemplate.CompiledToken;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Unified pre-compiled rich text template combining Adventure {@link MiniMessage},
 * {@code %ns_params%} placeholders (via {@link CompiledPlaceholderTemplate}), and
 * {@code {namespace.key:-default}} {@link TextParams} parameters in a single compile pass.
 *
 * <p>Static templates cache their deserialized {@link Component} once at compile time; dynamic
 * templates rewrite tokens into synthetic MiniMessage tags to preserve native styling while
 * preventing tag injection. Supports pre-deserialization value snapshots ({@link #evaluateValues}
 * and {@link #renderFromValues}), plain-text evaluation, and multi-line block expansion.
 */
@ThreadSafe
public final class CompiledRichText {

    private static final MiniMessage DEFAULT_MINI = MiniMessage.miniMessage();
    private static final MiniMessage SPRITE_MINI = MiniMessage.builder()
            .editTags(b -> b.resolver(RichTextCompiler.ITEM_SPRITE_RESOLVER))
            .build();
    private static final String[] EMPTY_VALUES = new String[0];

    sealed interface Part permits LiteralPart, PapiPart, ParamPart {}
    record LiteralPart(String text) implements Part {}
    record PapiPart(CompiledToken token) implements Part {}
    record ParamPart(String key, @Nullable String defaultValue) implements Part {}

    private final String raw;
    private final MiniMessage miniMessage;
    private final @Nullable TagResolver bakedResolver;
    private final Part[] parts;
    private final CompiledToken[] papiTokens;
    private final boolean hasPapi;
    private final boolean hasParams;
    private final boolean hasDynamicSprite;
    private final boolean requiresViewer;
    private final @Nullable String pureParamKey;
    private final Component staticComponent;
    private final String syntheticTemplate;

    private CompiledRichText(
            String raw, MiniMessage miniMessage, @Nullable TagResolver bakedResolver, RichTextCompiler.CompiledParts compiled
    ) {
        this.raw = raw;
        this.miniMessage = miniMessage;
        this.bakedResolver = bakedResolver;
        this.parts = compiled.parts();
        this.papiTokens = compiled.papiTokens();
        this.hasPapi = papiTokens.length > 0;
        this.hasParams = compiled.hasParams();
        this.hasDynamicSprite = compiled.hasDynamicSprite();
        this.requiresViewer = compiled.requiresViewer();
        this.pureParamKey = compiled.pureParamKey();
        this.staticComponent = bakedResolver != null
                ? miniMessage.deserialize(raw, bakedResolver)
                : miniMessage.deserialize(raw);
        this.syntheticTemplate = compiled.syntheticTemplate();
    }

    public static CompiledRichText compile(String raw) {
        return compile(raw, DEFAULT_MINI, null);
    }

    public static CompiledRichText compile(String raw, @Nullable TagResolver bakedResolver) {
        return compile(raw, DEFAULT_MINI, bakedResolver);
    }

    public static CompiledRichText compile(String raw, MiniMessage miniMessage, @Nullable TagResolver bakedResolver) {
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(miniMessage, "miniMessage");
        RichTextCompiler.CompiledParts compiled = RichTextCompiler.compile(raw);
        MiniMessage effectiveMini = (miniMessage == DEFAULT_MINI && compiled.hasSpriteTag()) ? SPRITE_MINI : miniMessage;
        return new CompiledRichText(raw, effectiveMini, bakedResolver, compiled);
    }

    public String raw() { return raw; }
    public boolean isStatic() { return !hasPapi && !hasParams && !hasDynamicSprite; }
    public boolean hasPlaceholders() { return hasPapi; }
    public int placeholderCount() { return papiTokens.length; }
    /** Read-only access to a parsed placeholder, for validation before this template is evaluated. */
    public CompiledToken placeholder(int index) { return papiTokens[index]; }
    public boolean hasParams() { return hasParams; }
    public boolean isDynamic() { return hasPapi || hasParams || hasDynamicSprite; }
    public boolean requiresViewer() { return requiresViewer; }
    public @Nullable String pureParamKey() { return pureParamKey; }
    public Component staticComponent() { return staticComponent; }

    /** Evaluates all {@code %...%} tokens into a pre-deserialization snapshot for diff skipping. */
    @HotPath
    public String[] evaluateValues(
            PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer
    ) {
        if (papiTokens.length == 0) return EMPTY_VALUES;
        String[] values = new String[papiTokens.length];
        sampleInto(service, primary, viewer, values);
        return values;
    }

    /** Updates a caller-owned buffer once per sample, returning whether any value changed. */
    public boolean sampleInto(PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer,
            String[] values) {
        if (values.length != papiTokens.length) throw new IllegalArgumentException("Wrong placeholder buffer size");
        boolean changed = false;
        for (int i = 0; i < papiTokens.length; i++) {
            String value = papiTokens[i].resolve(service, primary, viewer);
            if (!java.util.Objects.equals(values[i], value)) {
                values[i] = value;
                changed = true;
            }
        }
        return changed;
    }

    /** Renders plain text resolving both {@code %...%} and {@code {...}} parameters. */
    @HotPath
    public String renderPlain(
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            @Nullable TextParams params
    ) {
        if (isStatic()) return raw;
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < parts.length; i++) {
            switch (parts[i]) {
                case LiteralPart lit -> sb.append(lit.text());
                case PapiPart p -> sb.append(
                        placeholders != null ? p.token().resolve(placeholders, primary, viewer) : p.token().fallback()
                );
                case ParamPart p -> sb.append(resolvePlainParam(p, params));
            }
        }
        return sb.toString();
    }

    /** Renders using only the pre-compiled static component or extra Adventure {@link TagResolver}s. */
    @HotPath
    public Component render(TagResolver... extraResolvers) {
        if (extraResolvers.length == 0 && !hasDynamicSprite) return staticComponent;
        if (extraResolvers.length == 0) {
            return bakedResolver != null ? miniMessage.deserialize(raw, bakedResolver) : miniMessage.deserialize(raw);
        }
        return miniMessage.deserialize(raw, combineResolvers(bakedResolver, extraResolvers));
    }

    /** Renders resolving {@code %...%} placeholders via Adventure's native {@link MiniMessage}. */
    @HotPath
    public Component render(
            @Nullable PlaceholderService service,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            TagResolver... extraResolvers
    ) {
        return render(service, primary, viewer, null, extraResolvers);
    }

    /** Renders resolving both {@code %...%} placeholders and {@code {...}} {@link TextParams}. */
    @HotPath
    public Component render(
            @Nullable PlaceholderService service,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            @Nullable TextParams params,
            TagResolver... extraResolvers
    ) {
        if (isStatic()) return render(extraResolvers);
        TagResolver.Builder builder = startResolverBuilder(extraResolvers);
        int tagIndex = 0;
        for (int i = 0; i < parts.length; i++) {
            switch (parts[i]) {
                case LiteralPart ignored -> {}
                case PapiPart p -> {
                    String val = service != null ? p.token().resolve(service, primary, viewer) : p.token().fallback();
                    builder.resolver(TagResolver.resolver(
                            RichTextCompiler.SYNTHETIC_TAG_PREFIX + tagIndex++,
                            Tag.inserting(LegacyTextConverter.toSafeComponent(val))
                    ));
                }
                case ParamPart p -> builder.resolver(TagResolver.resolver(
                        RichTextCompiler.SYNTHETIC_TAG_PREFIX + tagIndex++,
                        Tag.inserting(resolveComponentParam(p, params))
                ));
            }
        }
        return miniMessage.deserialize(syntheticTemplate, builder.build());
    }

    /** Renders directly from a pre-evaluated {@link #evaluateValues} snapshot. */
    @HotPath
    public Component renderFromValues(@Nullable String[] values, TagResolver... extraResolvers) {
        return renderSampled(values, null, extraResolvers);
    }

    /** Renders one sampled placeholder snapshot together with typed parameters. */
    public Component renderSampled(@Nullable String[] values, @Nullable TextParams params, TagResolver... extraResolvers) {
        if (values != null && values.length != papiTokens.length) {
            throw new IllegalArgumentException("Wrong placeholder buffer size: " + values.length + " != " + papiTokens.length);
        }
        if (isStatic()) return render(extraResolvers);
        TagResolver.Builder builder = startResolverBuilder(extraResolvers);
        int tagIndex = 0;
        int papiIndex = 0;
        for (int i = 0; i < parts.length; i++) {
            switch (parts[i]) {
                case LiteralPart ignored -> {}
                case PapiPart p -> {
                    String val = (values != null && values[papiIndex] != null)
                            ? values[papiIndex] : p.token().fallback();
                    papiIndex++;
                    builder.resolver(TagResolver.resolver(
                            RichTextCompiler.SYNTHETIC_TAG_PREFIX + tagIndex++,
                            Tag.inserting(LegacyTextConverter.toSafeComponent(val))
                    ));
                }
                case ParamPart p -> builder.resolver(TagResolver.resolver(
                        RichTextCompiler.SYNTHETIC_TAG_PREFIX + tagIndex++,
                        Tag.inserting(resolveComponentParam(p, params))
                ));
            }
        }
        return miniMessage.deserialize(syntheticTemplate, builder.build());
    }

    /** Expands multi-line templates with lossless {@link Component} blocks and adjacent blank-line folding. */
    public static List<Component> renderLines(
            List<CompiledRichText> templates,
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            @Nullable TextParams params,
            TagResolver... extraResolvers
    ) {
        if (templates.isEmpty()) return List.of();
        if (placeholders != null && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> RichTextLines.renderLines(
                    templates, placeholders, primary, viewer, params, extraResolvers
            ));
        }
        return RichTextLines.renderLines(templates, placeholders, primary, viewer, params, extraResolvers);
    }

    private TagResolver.Builder startResolverBuilder(TagResolver[] extraResolvers) {
        TagResolver.Builder builder = TagResolver.builder();
        if (bakedResolver != null) builder.resolver(bakedResolver);
        if (extraResolvers.length > 0) builder.resolvers(extraResolvers);
        return builder;
    }

    private static String resolvePlainParam(ParamPart part, @Nullable TextParams params) {
        String val = params != null ? params.string(part.key()) : null;
        if (val != null) return val;
        return part.defaultValue() != null ? part.defaultValue() : "";
    }

    private static Component resolveComponentParam(ParamPart part, @Nullable TextParams params) {
        if (params != null) {
            Component comp = params.component(part.key());
            if (comp != null) return comp;
            String val = params.string(part.key());
            if (val != null) {
                return params.isUntrusted(part.key()) ? Component.text(val) : LegacyTextConverter.toSafeComponent(val);
            }
        }
        return part.defaultValue() != null ? LegacyTextConverter.toSafeComponent(part.defaultValue()) : Component.empty();
    }

    private static TagResolver combineResolvers(@Nullable TagResolver baked, TagResolver[] extra) {
        if (baked == null) return extra.length == 1 ? extra[0] : TagResolver.builder().resolvers(extra).build();
        if (extra.length == 1) return TagResolver.resolver(baked, extra[0]);
        return TagResolver.builder().resolver(baked).resolvers(extra).build();
    }
}

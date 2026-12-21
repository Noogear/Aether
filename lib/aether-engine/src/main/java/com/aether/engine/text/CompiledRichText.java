package com.aether.engine.text;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Lean pre-compiled MiniMessage + {@code %...%} rich text template built directly on Adventure's
 * native {@link MiniMessage} (zero custom MiniMessage re-implementation):
 * <ul>
 *   <li>Static templates pre-render once at compile time for O(1) zero-allocation returns</li>
 *   <li>Dynamic templates pre-rewrite {@code %...%} into synthetic MiniMessage tags ({@code <__ap0>}, ...)
 *       resolved via {@link LegacyTextConverter} to preserve full native Adventure styling while
 *       blocking tag injection</li>
 *   <li>Exposes {@link #evaluateValues} + {@link #renderFromValues} for pre-deserialization diff skips</li>
 * </ul>
 */
@ThreadSafe
public final class CompiledRichText {

    private static final MiniMessage DEFAULT_MINI = MiniMessage.miniMessage();
    private static final String SYNTHETIC_TAG_PREFIX = "__ap";

    private final String raw;
    private final MiniMessage miniMessage;
    private final @Nullable TagResolver bakedResolver;
    private final CompiledPlaceholderTemplate template;
    private final Component staticComponent;
    private final @Nullable String syntheticTemplate;

    private CompiledRichText(
            String raw, MiniMessage miniMessage, @Nullable TagResolver bakedResolver,
            CompiledPlaceholderTemplate template
    ) {
        this.raw = raw;
        this.miniMessage = miniMessage;
        this.bakedResolver = bakedResolver;
        this.template = template;
        this.staticComponent = bakedResolver != null
                ? miniMessage.deserialize(raw, bakedResolver)
                : miniMessage.deserialize(raw);
        this.syntheticTemplate = template.isStatic() ? null : buildSyntheticTemplate(template);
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
        return new CompiledRichText(raw, miniMessage, bakedResolver, CompiledPlaceholderTemplate.compile(raw));
    }

    public String raw() { return raw; }
    public boolean isStatic() { return template.isStatic(); }
    public boolean hasPlaceholders() { return template.hasTokens(); }
    public boolean requiresViewer() { return template.requiresViewer(); }
    public Component staticComponent() { return staticComponent; }
    public CompiledPlaceholderTemplate placeholderTemplate() { return template; }

    /** Evaluates all placeholder tokens into a pre-deserialization snapshot for diff skipping. */
    @HotPath
    public String[] evaluateValues(
            PlaceholderService service, @Nullable OfflinePlayer primary, @Nullable Player viewer
    ) {
        return template.evaluateTokenValues(service, primary, viewer);
    }

    /** Renders using only the pre-compiled static component or extra Adventure {@link TagResolver}s. */
    @HotPath
    public Component render(TagResolver... extraResolvers) {
        if (extraResolvers.length == 0) return staticComponent;
        return miniMessage.deserialize(raw, combineResolvers(bakedResolver, extraResolvers));
    }

    /** Renders resolving placeholders via Adventure's native {@link MiniMessage} with injection safety. */
    @HotPath
    public Component render(
            @Nullable PlaceholderService service,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            TagResolver... extraResolvers
    ) {
        if (template.isStatic() || service == null) return render(extraResolvers);
        return renderFromValues(template.evaluateTokenValues(service, primary, viewer), extraResolvers);
    }

    /** Renders directly from a pre-evaluated {@link #evaluateValues} snapshot. */
    @HotPath
    public Component renderFromValues(@Nullable String[] values, TagResolver... extraResolvers) {
        if (template.isStatic()) return render(extraResolvers);
        TagResolver.Builder builder = TagResolver.builder();
        if (bakedResolver != null) builder.resolver(bakedResolver);
        if (extraResolvers.length > 0) builder.resolvers(extraResolvers);
        for (int i = 0, n = template.tokenCount(); i < n; i++) {
            CompiledPlaceholderTemplate.CompiledToken token = template.token(i);
            String val = (values != null && i < values.length && values[i] != null) ? values[i] : token.fallback();
            builder.resolver(TagResolver.resolver(SYNTHETIC_TAG_PREFIX + i,
                    Tag.inserting(LegacyTextConverter.toSafeComponent(val))));
        }
        return miniMessage.deserialize(Objects.requireNonNull(syntheticTemplate), builder.build());
    }

    private static String buildSyntheticTemplate(CompiledPlaceholderTemplate tpl) {
        String[] lits = tpl.literals();
        int n = tpl.tokenCount();
        StringBuilder sb = new StringBuilder(tpl.raw().length() + n * 4);
        for (int i = 0; i < n; i++) {
            sb.append(lits[i]).append('<').append(SYNTHETIC_TAG_PREFIX).append(i).append('>');
        }
        return sb.append(lits[n]).toString();
    }

    private static TagResolver combineResolvers(@Nullable TagResolver baked, TagResolver[] extra) {
        if (baked == null) return extra.length == 1 ? extra[0] : TagResolver.builder().resolvers(extra).build();
        if (extra.length == 1) return TagResolver.resolver(baked, extra[0]);
        return TagResolver.builder().resolver(baked).resolvers(extra).build();
    }
}

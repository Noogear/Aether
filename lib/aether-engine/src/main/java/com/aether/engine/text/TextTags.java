package com.aether.engine.text;

import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

import java.util.Objects;

/**
 * Ergonomic, injection-safe helpers returning native Adventure {@link TagResolver} instances.
 * Plain values default to {@link Placeholder#unparsed(String, String)} so untrusted player input
 * can never inject MiniMessage formatting tags.
 */
public final class TextTags {

    private TextTags() {}

    public static TagResolver of(String key, Object value) {
        Objects.requireNonNull(key, "key");
        if (value instanceof ComponentLike componentLike) {
            return Placeholder.component(key, componentLike);
        }
        return Placeholder.unparsed(key, String.valueOf(value));
    }

    public static TagResolver of(String k1, Object v1, String k2, Object v2) {
        return TagResolver.resolver(of(k1, v1), of(k2, v2));
    }

    public static TagResolver of(String k1, Object v1, String k2, Object v2, String k3, Object v3) {
        return TagResolver.resolver(of(k1, v1), of(k2, v2), of(k3, v3));
    }

    public static TagResolver of(
            String k1, Object v1,
            String k2, Object v2,
            String k3, Object v3,
            String k4, Object v4
    ) {
        return TagResolver.resolver(of(k1, v1), of(k2, v2), of(k3, v3), of(k4, v4));
    }

    /** Explicitly parses a trusted MiniMessage snippet as a tag value. */
    public static TagResolver parsed(String key, String miniMessage) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(miniMessage, "miniMessage");
        return Placeholder.parsed(key, miniMessage);
    }
}

package com.aether.engine.ui.view.canvas;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * L2 Service Provider Interfaces decoupling Dialog Canvas rendering from external resource-pack
 * and font providers (implemented in {@code lib:aether-compat}).
 */
@ThreadSafe
public final class CanvasProviders {

    private CanvasProviders() {}

    /**
     * Resolved bitmap glyph ready to be emitted directly as a native {@code font + codepoint}
     * Adventure component so downstream packet interceptors can skip re-serialization.
     */
    public record Glyph(String text, Key font, int advance) {
        public Glyph {
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(font, "font");
            if (advance < 0) throw new IllegalArgumentException("Glyph advance must be >= 0: " + advance);
        }

        /** Materializes this glyph with bold disabled and optional runtime GPU tinting. */
        public Component toComponent(@Nullable TextColor tint) {
            Component comp = Component.text(text)
                    .font(font)
                    .decoration(TextDecoration.BOLD, false);
            if (tint != null) {
                comp = comp.color(tint).shadowColor(ShadowColor.none());
            }
            return comp;
        }
    }

    /** Metadata for an available custom emoji exposed to canvas text replacement and pickers. */
    public record EmojiEntry(
            String id,
            List<String> keywords,
            String permission,
            Component glyph
    ) {
        public EmojiEntry {
            Objects.requireNonNull(id, "id");
            keywords = List.copyOf(Objects.requireNonNull(keywords, "keywords"));
            permission = Objects.requireNonNull(permission, "permission");
            Objects.requireNonNull(glyph, "glyph");
        }
    }

    /** Resolves named image or NineSlice tile glyphs for a given vertical pixel offset. */
    @ThreadSafe
    @FunctionalInterface
    public interface GlyphProvider {
        /** Returns the resolved glyph for {@code id} at vertical offset {@code yOffset}, or {@code null}. */
        @Nullable Glyph find(String id, int yOffset);
    }

    /** Produces horizontal pixel cursor movement components (positive or negative). */
    @ThreadSafe
    @FunctionalInterface
    public interface OffsetProvider {
        /** Returns a component advancing the text cursor horizontally by {@code pixels}. */
        Component move(int pixels);
    }

    /** Supplies exact measured character advances from a compiled resource pack font. */
    @ThreadSafe
    @FunctionalInterface
    public interface FontMetricsProvider {
        /** Returns exact pixel advance for {@code codePoint}, or {@code <= 0F} when unknown. */
        float advance(int codePoint);
    }

    /** Replaces inline emoji tokens and enumerates viewer-permitted emojis for pickers. */
    @ThreadSafe
    public interface EmojiProvider {
        /** Replaces permitted emoji keywords in {@code input} with native font glyph components. */
        Component replaceEmojis(Component input, @Nullable Player viewer);

        /** Lists emojis accessible to {@code viewer} (or all emojis when {@code viewer} is null). */
        List<EmojiEntry> availableEmojis(@Nullable Player viewer);
    }
}

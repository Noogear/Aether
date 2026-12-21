package com.aether.engine.text;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.tag.standard.StandardTags;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/**
 * Injection-proof MiniMessage parser with tiered {@link SafeProfile} whitelists, pure-plain zero-parser
 * fast paths, control-character &amp; legacy section-code rejection, and dual raw/visible length guards.
 */
@ThreadSafe
public final class SafeMiniMessage {

    private static final char LEGACY_SECTION_CHAR = '\u00A7';
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    /** Tiered tag whitelists for untrusted player inputs (strictly blocking obfuscated/font/nbt/selector/run_command). */
    public enum SafeProfile {
        /** Strips/ignores all tags and returns literal plain text. */
        PLAIN,
        /** Allows named/hex colors and {@code <reset>} only. */
        COLOR_BASIC,
        /** Allows colors, gradients, rainbows, transitions, and {@code <reset>}. */
        COLOR_GRADIENT,
        /** Standard safe user formatting: colors, gradients, bold/italic/underlined/strikethrough, and reset. */
        SAFE_USER,
        /** Chat-safe interactive profile adding {@code <hover>} and {@code suggest_command}/{@code copy_to_clipboard} clicks. */
        CHAT_INTERACTIVE
    }

    /** Validation rejection cause returned by {@link #parseAndValidate}. */
    public enum RejectReason {
        RAW_TOO_LONG,
        VISIBLE_TOO_SHORT,
        VISIBLE_TOO_LONG,
        FORBIDDEN_CONTROL_CHAR
    }

    /** Exhaustive Java 25 sealed result for validated untrusted MiniMessage text. */
    public sealed interface ParseResult permits ParseResult.Ok, ParseResult.Rejected {
        record Ok(String canonicalRaw, String plainText, Component component) implements ParseResult {
            public int visibleLength() { return plainText.length(); }
        }
        record Rejected(RejectReason reason, int measuredLength, int limit) implements ParseResult {}
    }

    private static final TagResolver SAFE_DECORATIONS = TagResolver.resolver(
            StandardTags.decorations(TextDecoration.BOLD),
            StandardTags.decorations(TextDecoration.ITALIC),
            StandardTags.decorations(TextDecoration.UNDERLINED),
            StandardTags.decorations(TextDecoration.STRIKETHROUGH)
    );

    private static final TagResolver SAFE_CLICK = TagResolver.resolver("click", (args, ctx) -> {
        if (!args.hasNext()) return null;
        String action = args.pop().value().strip().toLowerCase(Locale.ROOT);
        if (!args.hasNext()) return null;
        String value = args.pop().value();
        return switch (action) {
            case "suggest_command" -> Tag.styling(ClickEvent.suggestCommand(value));
            case "copy_to_clipboard" -> Tag.styling(ClickEvent.copyToClipboard(value));
            default -> null;
        };
    });

    private static final MiniMessage MM_PLAIN = MiniMessage.builder().tags(TagResolver.empty()).build();
    private static final MiniMessage MM_COLOR_BASIC = MiniMessage.builder()
            .tags(TagResolver.resolver(StandardTags.color(), StandardTags.reset())).build();
    private static final MiniMessage MM_COLOR_GRADIENT = MiniMessage.builder()
            .tags(TagResolver.resolver(
                    StandardTags.color(), StandardTags.gradient(), StandardTags.rainbow(),
                    StandardTags.transition(), StandardTags.reset()
            )).build();
    private static final MiniMessage MM_SAFE_USER = MiniMessage.builder()
            .tags(TagResolver.resolver(
                    StandardTags.color(), StandardTags.gradient(), StandardTags.rainbow(),
                    StandardTags.transition(), SAFE_DECORATIONS, StandardTags.reset()
            )).build();
    private static final MiniMessage MM_CHAT_INTERACTIVE = MiniMessage.builder()
            .tags(TagResolver.resolver(
                    StandardTags.color(), StandardTags.gradient(), StandardTags.rainbow(),
                    StandardTags.transition(), SAFE_DECORATIONS, StandardTags.hoverEvent(),
                    SAFE_CLICK, StandardTags.reset()
            )).build();

    private SafeMiniMessage() {}

    /** Returns the pre-built immutable {@link MiniMessage} instance for {@code profile}. */
    public static MiniMessage forProfile(SafeProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return switch (profile) {
            case PLAIN -> MM_PLAIN;
            case COLOR_BASIC -> MM_COLOR_BASIC;
            case COLOR_GRADIENT -> MM_COLOR_GRADIENT;
            case SAFE_USER -> MM_SAFE_USER;
            case CHAT_INTERACTIVE -> MM_CHAT_INTERACTIVE;
        };
    }

    /** Deserializes untrusted text using {@code profile}, taking a zero-parser fast path for pure plain text. */
    public static Component deserialize(SafeProfile profile, @Nullable String input) {
        Objects.requireNonNull(profile, "profile");
        if (input == null || input.isEmpty()) return Component.empty();
        if (profile == SafeProfile.PLAIN || isPurePlain(input)) return Component.text(input);
        return forProfile(profile).deserialize(input);
    }

    /** Parses and validates untrusted single-line input (rejects control characters, newlines, and legacy section codes). */
    public static ParseResult parseAndValidate(
            SafeProfile profile,
            @Nullable String input,
            int minVisibleLength,
            int maxVisibleLength,
            int maxRawLength
    ) {
        return parseAndValidate(profile, input, minVisibleLength, maxVisibleLength, maxRawLength, false);
    }

    /** Parses and validates untrusted input with raw/visible length bounds and optional newline allowance. */
    public static ParseResult parseAndValidate(
            SafeProfile profile,
            @Nullable String input,
            int minVisibleLength,
            int maxVisibleLength,
            int maxRawLength,
            boolean allowNewlines
    ) {
        Objects.requireNonNull(profile, "profile");
        String raw = input != null ? input.strip() : "";
        if (maxRawLength > 0 && raw.length() > maxRawLength) {
            return new ParseResult.Rejected(RejectReason.RAW_TOO_LONG, raw.length(), maxRawLength);
        }
        int badIdx = findForbiddenControlChar(raw, allowNewlines);
        if (badIdx >= 0) {
            return new ParseResult.Rejected(RejectReason.FORBIDDEN_CONTROL_CHAR, badIdx, 0);
        }
        return buildValidatedResult(profile, raw, minVisibleLength, maxVisibleLength);
    }

    /** Extracts unformatted plain text from an Adventure {@link Component}. */
    public static String plainText(@Nullable Component component) {
        return component == null ? "" : PLAIN.serialize(component);
    }

    /** Returns {@code true} when {@code input} contains no MiniMessage delimiters ({@code '<'} or {@code '\\'}). */
    public static boolean isPurePlain(String input) {
        for (int i = 0, n = input.length(); i < n; i++) {
            char c = input.charAt(i);
            if (c == '<' || c == '\\') return false;
        }
        return true;
    }

    private static ParseResult buildValidatedResult(
            SafeProfile profile, String raw, int minVisibleLength, int maxVisibleLength
    ) {
        Component parsed;
        String plain;
        String canonical;
        if (profile == SafeProfile.PLAIN || isPurePlain(raw)) {
            parsed = raw.isEmpty() ? Component.empty() : Component.text(raw);
            plain = raw;
            canonical = raw;
        } else {
            MiniMessage mm = forProfile(profile);
            parsed = mm.deserialize(raw);
            plain = PLAIN.serialize(parsed);
            canonical = mm.serialize(parsed);
        }
        int visLen = plain.length();
        if (minVisibleLength > 0 && visLen < minVisibleLength) {
            return new ParseResult.Rejected(RejectReason.VISIBLE_TOO_SHORT, visLen, minVisibleLength);
        }
        if (maxVisibleLength > 0 && visLen > maxVisibleLength) {
            return new ParseResult.Rejected(RejectReason.VISIBLE_TOO_LONG, visLen, maxVisibleLength);
        }
        return new ParseResult.Ok(canonical, plain, parsed);
    }

    private static int findForbiddenControlChar(String raw, boolean allowNewlines) {
        for (int i = 0, n = raw.length(); i < n; i++) {
            char c = raw.charAt(i);
            if (c == LEGACY_SECTION_CHAR || c == 0x7F) return i;
            if (c < 0x20 && !(allowNewlines && c == '\n')) return i;
        }
        return -1;
    }
}

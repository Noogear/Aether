package com.aether.engine.text;

import com.aether.core.contract.HotPath;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

/**
 * Thin, injection-safe bridge delegating legacy {@code §}/{@code &}/{@code &#RRGGBB}
 * strings returned by third-party placeholders directly to Adventure's native
 * {@link LegacyComponentSerializer}, returning plain values directly without serializer overhead.
 */
public final class LegacyTextConverter {

    private static final LegacyComponentSerializer SECTION = LegacyComponentSerializer.builder()
            .character('§')
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private static final LegacyComponentSerializer AMPERSAND = LegacyComponentSerializer.builder()
            .character('&')
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private LegacyTextConverter() {}

    /** Converts {@code value} into an injection-safe Adventure {@link Component}. */
    @HotPath
    public static Component toSafeComponent(String value) {
        if (value.isEmpty()) return Component.empty();
        boolean hasSection = value.indexOf('§') >= 0;
        boolean hasAmpersand = value.indexOf('&') >= 0;
        if (!hasSection && !hasAmpersand) return Component.text(value);
        if (hasSection && !hasAmpersand) return SECTION.deserialize(value);
        if (!hasSection) return AMPERSAND.deserialize(value);
        return SECTION.deserialize(value.replace('&', '§'));
    }
}

package com.aether.engine.skin;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Declarative skin reference resolved by {@link SkinService} across static textures, live online
 * players, Paper's {@code PaperFilledProfileCache}, offline snapshots, and registered {@link SkinProvider}s.
 */
public sealed interface SkinSource permits
        SkinSource.Texture,
        SkinSource.PlayerId,
        SkinSource.Named,
        SkinSource.Url,
        SkinSource.Mirror {

    /** Static base64 texture value with optional Mojang signature. */
    record Texture(String value, @Nullable String signature) implements SkinSource {
        public Texture {
            Objects.requireNonNull(value, "value");
            String trimmed = value.strip();
            if (trimmed.isEmpty()) throw new IllegalArgumentException("Texture value must not be blank");
            value = trimmed;
            signature = (signature == null || signature.isBlank()) ? null : signature.strip();
        }

        public ResolvedSkin toResolvedSkin() {
            return new ResolvedSkin(value, signature);
        }
    }

    /** Target player UUID (with optional last known username for external provider / fallback resolution). */
    record PlayerId(UUID uuid, @Nullable String lastKnownName) implements SkinSource {
        public PlayerId {
            Objects.requireNonNull(uuid, "uuid");
            lastKnownName = (lastKnownName == null || lastKnownName.isBlank()) ? null : lastKnownName.strip();
        }
    }

    /** Player name or external custom skin identifier. */
    record Named(String name, boolean externalOnly) implements SkinSource {
        public Named {
            Objects.requireNonNull(name, "name");
            String trimmed = name.strip();
            if (trimmed.isEmpty()) throw new IllegalArgumentException("Skin name must not be blank");
            name = trimmed;
        }
    }

    /** Remote skin image URL (resolved via an installed external {@link SkinProvider} when available). */
    record Url(String url, boolean slim) implements SkinSource {
        public Url {
            Objects.requireNonNull(url, "url");
            String trimmed = url.strip();
            if (trimmed.isEmpty()) throw new IllegalArgumentException("Skin URL must not be blank");
            url = trimmed;
        }
    }

    /** Mirrors the current live skin of the context player (e.g. pet owner or GUI viewer). */
    enum Mirror implements SkinSource {
        INSTANCE
    }

    static SkinSource mirror() { return Mirror.INSTANCE; }
    static SkinSource texture(String value, @Nullable String signature) { return new Texture(value, signature); }
    static SkinSource player(UUID uuid, @Nullable String name) { return new PlayerId(uuid, name); }
    static SkinSource named(String name) { return new Named(name, false); }
    static SkinSource external(String name) { return new Named(name, true); }
    static SkinSource url(String url, boolean slim) { return new Url(url, slim); }

    /**
     * Parses a declarative YAML skin string: {@code mirror}, {@code external:<name>} (or alias {@code sr:<name>}),
     * {@code url:<http...>}, {@code slim-url:<http...>}, {@code uuid:<uuid>}, {@code texture:<base64>},
     * bare HTTP(S) URLs, bare UUIDs, bare base64 payloads, or bare player names.
     */
    static @Nullable SkinSource parse(@Nullable String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if ("mirror".equals(lower)) return Mirror.INSTANCE;
        if (lower.startsWith("http://") || lower.startsWith("https://")) return new Url(trimmed, false);
        int colon = lower.indexOf(':');
        if (colon > 0) {
            SkinSource prefixed = tryParsePrefixed(lower.substring(0, colon), trimmed.substring(colon + 1).strip());
            if (prefixed != null) return prefixed;
        }
        UUID parsedUuid = tryParseUuid(trimmed);
        if (parsedUuid != null) return new PlayerId(parsedUuid, null);
        if (trimmed.length() >= 60 && trimmed.indexOf(' ') < 0) return new Texture(trimmed, null);
        return new Named(trimmed, false);
    }

    private static @Nullable SkinSource tryParsePrefixed(String prefix, String payload) {
        return switch (prefix) {
            case "external", "sr" -> new Named(requirePayload(prefix, payload), true);
            case "url" -> new Url(requirePayload(prefix, payload), false);
            case "slim-url" -> new Url(requirePayload(prefix, payload), true);
            case "texture" -> new Texture(requirePayload(prefix, payload), null);
            case "uuid" -> {
                String text = requirePayload(prefix, payload);
                UUID id = tryParseUuid(text);
                if (id == null) throw new IllegalArgumentException("Invalid UUID in skin source: " + text);
                yield new PlayerId(id, null);
            }
            default -> null;
        };
    }

    private static String requirePayload(String prefix, String payload) {
        if (payload.isEmpty()) {
            throw new IllegalArgumentException("Skin source prefix '" + prefix + ":' requires a non-empty payload");
        }
        return payload;
    }

    private static @Nullable UUID tryParseUuid(String candidate) {
        if (candidate.length() != 36 || candidate.charAt(8) != '-' || candidate.charAt(13) != '-') return null;
        try {
            return UUID.fromString(candidate);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}

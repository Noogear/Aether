package com.aether.pets.api;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;

/**
 * Positioning and mount modes supported by active floating pets.
 */
public enum PetMode {

    /** Hysteresis comfort-radius hover around the owner. */
    COMFORT_HOVER("hover"),
    /** Offset flight anchored behind the owner's shoulder. */
    SHOULDER_FOLLOW("shoulder"),
    /** External vehicle mount attached directly above the owner's head. */
    HEAD_MOUNT("head");

    private static final PetMode[] VALUES = values();
    private static final Map<String, PetMode> BY_TOKEN = java.util.Arrays.stream(VALUES)
            .flatMap(mode -> java.util.stream.Stream.of(mode.id, mode.name().toLowerCase(Locale.ROOT))
                    .distinct().map(token -> Map.entry(token, mode)))
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

    private final String id;

    PetMode(String id) {
        this.id = id;
    }

    /** Returns the canonical lowercase command and placeholder token for this mode. */
    public String id() {
        return id;
    }

    /** Advances to the next mode in declaration order. */
    public PetMode cycle() {
        return VALUES[(ordinal() + 1) % VALUES.length];
    }

    /** Parses a mode name or short alias case-insensitively, returning {@code null} when unknown. */
    public static @Nullable PetMode parse(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return norm.isEmpty() ? null : BY_TOKEN.get(norm);
    }
}

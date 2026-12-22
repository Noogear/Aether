package com.aether.pets.api;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;

/**
 * Positioning and mount modes supported by active floating pets.
 */
public enum PetMode {

    /** Hysteresis comfort-radius hover around the owner. */
    COMFORT_HOVER("hover", false),
    /** Offset flight anchored behind the owner's shoulder. */
    SHOULDER_FOLLOW("shoulder", false),
    /** External vehicle mount attached directly above the owner's head. */
    HEAD_MOUNT("head", true),
    /** Perched on the owner's left shoulder. */
    PERCH_LEFT("perch_left", true),
    /** Perched on the owner's right shoulder. */
    PERCH_RIGHT("perch_right", true);

    private static final PetMode[] VALUES = values();
    private static final Map<String, PetMode> BY_TOKEN = Map.ofEntries(
            Map.entry("hover", COMFORT_HOVER),
            Map.entry("comfort_hover", COMFORT_HOVER),
            Map.entry("shoulder", SHOULDER_FOLLOW),
            Map.entry("shoulder_follow", SHOULDER_FOLLOW),
            Map.entry("head", HEAD_MOUNT),
            Map.entry("head_mount", HEAD_MOUNT),
            Map.entry("perch_left", PERCH_LEFT),
            Map.entry("left", PERCH_LEFT),
            Map.entry("perch_right", PERCH_RIGHT),
            Map.entry("right", PERCH_RIGHT)
    );

    private final String id;
    private final boolean perched;

    PetMode(String id, boolean perched) {
        this.id = id;
        this.perched = perched;
    }

    /** Returns the canonical lowercase command and placeholder token for this mode. */
    public String id() {
        return id;
    }

    /** Returns {@code true} for modes mounted or perched directly on the owner's body. */
    public boolean isPerched() {
        return perched;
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

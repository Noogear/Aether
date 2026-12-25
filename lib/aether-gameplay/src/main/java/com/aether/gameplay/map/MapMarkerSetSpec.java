package com.aether.gameplay.map;

import java.util.Objects;

/** Immutable specification of a web-map marker layer ({@link WebMapService}). */
public record MapMarkerSetSpec(
        String id,
        String label,
        boolean toggleable,
        boolean defaultHidden,
        int sorting
) {
    public MapMarkerSetSpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(label, "label");
        if (id.isBlank()) throw new IllegalArgumentException("MarkerSet id cannot be blank");
    }

    public static MapMarkerSetSpec of(String id, String label) {
        return new MapMarkerSetSpec(id, label, true, false, 0);
    }
}

package com.aether.pets.api;

import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable pet template definition decoded from YAML configuration.
 */
public record PetDefinition(
        String id,
        String displayName,
        String plainName,
        String permission,
        AppearanceSpec appearance,
        VisualSpec visual,
        BehaviorSpec behavior,
        MovementOverride movement
) {
    /** Appearance archetype selector, entity type, age flag, and custom trait properties. */
    public record AppearanceSpec(
            String type,
            EntityType entityType,
            boolean baby,
            Map<String, Object> properties
    ) {
        public AppearanceSpec {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(entityType, "entityType");
            if (properties == null || properties.isEmpty()) {
                properties = Map.of();
            } else {
                Map<String, Object> copy = new LinkedHashMap<>(properties.size());
                properties.forEach((k, v) -> {
                    if (k != null && v != null) {
                        copy.put(k, v);
                    }
                });
                properties = Collections.unmodifiableMap(copy);
            }
        }
    }

    /** Scale, height offset, default shoulder offset, and optional nametag Y override. */
    public record VisualSpec(
            double scale,
            double heightOffset,
            double shoulderX,
            double shoulderY,
            double shoulderZ,
            @Nullable Float nametagYOffsetOverride
    ) {}

    /** Interaction hitbox settings, idle action list, and optional default signature action. */
    public record BehaviorSpec(
            boolean interactable,
            float hitboxWidth,
            float hitboxHeight,
            List<String> idleActions,
            @Nullable String defaultAction
    ) {
        public BehaviorSpec {
            idleActions = idleActions == null || idleActions.isEmpty() ? List.of() : List.copyOf(idleActions);
        }
    }

    /** Optional per-pet overrides applied over global movement and perch defaults. */
    public record MovementOverride(
            @Nullable PetMode mode,
            @Nullable Double comfortRadius,
            @Nullable Double stopRadius,
            @Nullable Double personalRadius,
            @Nullable Double bobbingAmplitude,
            @Nullable Double bobbingFrequency
    ) {
        /** Shared empty override instance inheriting all global movement defaults. */
        public static final MovementOverride NONE = new MovementOverride(null, null, null, null, null, null);
    }

    public PetDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(plainName, "plainName");
        Objects.requireNonNull(permission, "permission");
        Objects.requireNonNull(appearance, "appearance");
        Objects.requireNonNull(visual, "visual");
        Objects.requireNonNull(behavior, "behavior");
        Objects.requireNonNull(movement, "movement");
    }
}

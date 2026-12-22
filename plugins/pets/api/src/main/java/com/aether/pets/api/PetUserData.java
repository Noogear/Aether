package com.aether.pets.api;

import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable persisted per-player pet state supporting copy-on-write updates and scoped equipment entries.
 */
public record PetUserData(
        UUID uuid,
        String username,
        String selectedPetId,
        Preferences preferences,
        Map<String, String> customEquipment
) {
    /** Toggleable display, mode, nickname, and visibility preferences for one player. */
    public record Preferences(
            boolean enabled,
            @Nullable String nickname,
            boolean nicknameVisible,
            boolean randomOnRespawn,
            PetMode mode,
            boolean hideOthers
    ) {
        public Preferences {
            Objects.requireNonNull(mode, "mode");
        }
    }

    public PetUserData {
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(selectedPetId, "selectedPetId");
        Objects.requireNonNull(preferences, "preferences");
        customEquipment = sanitizeEquipmentMap(customEquipment);
    }

    public boolean enabled() { return preferences.enabled(); }
    public @Nullable String nickname() { return preferences.nickname(); }
    public boolean nicknameVisible() { return preferences.nicknameVisible(); }
    public boolean randomOnRespawn() { return preferences.randomOnRespawn(); }
    public PetMode mode() { return preferences.mode(); }
    public boolean hideOthers() { return preferences.hideOthers(); }

    public PetUserData withUsername(String newUsername) {
        return new PetUserData(uuid, newUsername, selectedPetId, preferences, customEquipment);
    }

    public PetUserData withSelectedPet(String petId) {
        return new PetUserData(uuid, username, petId, preferences, customEquipment);
    }

    public PetUserData withEnabled(boolean enabled) {
        return withPreferences(new Preferences(
                enabled, preferences.nickname(), preferences.nicknameVisible(),
                preferences.randomOnRespawn(), preferences.mode(), preferences.hideOthers()
        ));
    }

    public PetUserData withNickname(@Nullable String nickname) {
        return withPreferences(new Preferences(
                preferences.enabled(), nickname, preferences.nicknameVisible(),
                preferences.randomOnRespawn(), preferences.mode(), preferences.hideOthers()
        ));
    }

    public PetUserData withNicknameVisible(boolean visible) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), visible,
                preferences.randomOnRespawn(), preferences.mode(), preferences.hideOthers()
        ));
    }

    public PetUserData withRandomOnRespawn(boolean random) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), preferences.nicknameVisible(),
                random, preferences.mode(), preferences.hideOthers()
        ));
    }

    public PetUserData withMode(PetMode mode) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), preferences.nicknameVisible(),
                preferences.randomOnRespawn(), Objects.requireNonNull(mode, "mode"), preferences.hideOthers()
        ));
    }

    public PetUserData withHideOthers(boolean hideOthers) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), preferences.nicknameVisible(),
                preferences.randomOnRespawn(), preferences.mode(), hideOthers
        ));
    }

    /** Returns a copy with one pet equipment slot updated or removed when {@code base64Bytes} is null or blank. */
    public PetUserData withEquipmentForPet(String petId, String slotKey, @Nullable String base64Bytes) {
        if (petId.isBlank() || slotKey.isBlank()) {
            return this;
        }
        String scoped = scopedEquipmentKey(petId, slotKey);
        Map<String, String> next = new LinkedHashMap<>(customEquipment);
        if (base64Bytes == null || base64Bytes.isBlank()) {
            next.remove(scoped);
        } else {
            next.put(scoped, base64Bytes);
        }
        return new PetUserData(uuid, username, selectedPetId, preferences, next);
    }

    /** Returns a copy with all equipment slots for {@code petId} removed. */
    public PetUserData withoutEquipmentForPet(String petId) {
        if (petId.isBlank() || customEquipment.isEmpty()) {
            return this;
        }
        String prefix = petId.toLowerCase(Locale.ROOT) + ":";
        Map<String, String> next = new LinkedHashMap<>(customEquipment.size());
        boolean changed = false;
        for (var entry : customEquipment.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                changed = true;
            } else {
                next.put(entry.getKey(), entry.getValue());
            }
        }
        return changed ? new PetUserData(uuid, username, selectedPetId, preferences, next) : this;
    }

    /** Returns a copy with a single equipment slot for {@code petId} removed. */
    public PetUserData withoutEquipmentSlot(String petId, String slotKey) {
        return withEquipmentForPet(petId, slotKey, null);
    }

    /** Formats the canonical lowercase persistence key {@code <petId>:<slotKey>}. */
    public static String scopedEquipmentKey(String petId, String slotKey) {
        String normalizedPet = petId.isBlank() ? "default" : petId.toLowerCase(Locale.ROOT);
        return normalizedPet + ":" + slotKey;
    }

    /** Returns an unmodifiable view of slot-to-base64 equipment entries belonging to {@code petId}. */
    public Map<String, String> equipmentForPet(@Nullable String petId) {
        if (petId == null || petId.isBlank() || customEquipment.isEmpty()) {
            return Map.of();
        }
        String prefix = petId.toLowerCase(Locale.ROOT) + ":";
        Map<String, String> out = new LinkedHashMap<>();
        for (var entry : customEquipment.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                out.put(entry.getKey().substring(prefix.length()), entry.getValue());
            }
        }
        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
    }

    /** Returns the persisted base64 payload for {@code (petId, slotKey)}, or {@code null} if unset. */
    public @Nullable String equipmentForPet(@Nullable String petId, @Nullable String slotKey) {
        if (petId == null || petId.isBlank() || slotKey == null || slotKey.isBlank()) {
            return null;
        }
        return customEquipment.get(scopedEquipmentKey(petId, slotKey));
    }

    private PetUserData withPreferences(Preferences nextPrefs) {
        return new PetUserData(uuid, username, selectedPetId, nextPrefs, customEquipment);
    }

    private static Map<String, String> sanitizeEquipmentMap(@Nullable Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>(source.size());
        source.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                copy.put(k, v);
            }
        });
        return copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
    }
}

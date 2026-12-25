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
public final class PetUserData {

    /** Toggleable display, mode, nickname, and visibility preferences for one player. */
    public record Preferences(
            boolean enabled,
            @Nullable String nickname,
            boolean nicknameVisible,
            boolean randomOnRespawn,
            PetMode mode,
            boolean hideOthers, boolean explicitMode
    ) {
        public Preferences(boolean enabled, @Nullable String nickname, boolean nicknameVisible,
                           boolean randomOnRespawn, PetMode mode, boolean hideOthers) {
            this(enabled, nickname, nicknameVisible, randomOnRespawn, mode, hideOthers, false);
        }

        public Preferences {
            Objects.requireNonNull(mode, "mode");
            if (nickname != null && nickname.isBlank()) {
                nickname = null;
            }
        }
    }

    private final UUID uuid;
    private final String username;
    private final String selectedPetId;
    private final Preferences preferences;
    private final Map<Slot, Equipment> customEquipment;
    private final Map<String, Equipment> selectedEquipment;
    private final String equippedCount;

    public PetUserData(UUID uuid, String username, String selectedPetId, Preferences preferences,
                       Map<Slot, Equipment> customEquipment) {
        this.uuid = Objects.requireNonNull(uuid, "uuid");
        this.username = Objects.requireNonNull(username, "username");
        this.selectedPetId = Objects.requireNonNull(selectedPetId, "selectedPetId");
        this.preferences = Objects.requireNonNull(preferences, "preferences");
        if (selectedPetId.isBlank() || selectedPetId.length() > 128) {
            throw new IllegalArgumentException("Invalid pet ID");
        }
        this.customEquipment = Map.copyOf(customEquipment);
        this.selectedEquipment = selectedItems(selectedPetId, this.customEquipment);
        this.equippedCount = Integer.toString(this.selectedEquipment.size());
    }

    public UUID uuid() { return uuid; }
    public String username() { return username; }
    public String selectedPetId() { return selectedPetId; }
    public Preferences preferences() { return preferences; }
    public Map<Slot, Equipment> customEquipment() { return customEquipment; }
    public Map<String, Equipment> selectedEquipment() { return selectedEquipment; }
    public String equippedCount() { return equippedCount; }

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
        return new PetUserData(uuid, username, petId, preferences, customEquipment).withEnabled(true);
    }

    public PetUserData withEnabled(boolean enabled) {
        return withPreferences(new Preferences(
                enabled, preferences.nickname(), preferences.nicknameVisible(),
                preferences.randomOnRespawn(), preferences.mode(), preferences.hideOthers(), preferences.explicitMode()
        ));
    }

    public PetUserData withNickname(@Nullable String nickname) {
        if (nickname != null && nickname.isBlank()) nickname = null;
        return withPreferences(new Preferences(
                preferences.enabled(), nickname, nickname != null && preferences.nicknameVisible(),
                preferences.randomOnRespawn(), preferences.mode(), preferences.hideOthers(), preferences.explicitMode()
        ));
    }

    public PetUserData withNicknameVisible(boolean visible) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), visible,
                preferences.randomOnRespawn(), preferences.mode(), preferences.hideOthers(), preferences.explicitMode()
        ));
    }

    public PetUserData withRandomOnRespawn(boolean random) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), preferences.nicknameVisible(),
                random, preferences.mode(), preferences.hideOthers(), preferences.explicitMode()
        ));
    }

    public PetUserData withMode(PetMode mode) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), preferences.nicknameVisible(),
                preferences.randomOnRespawn(), Objects.requireNonNull(mode, "mode"), preferences.hideOthers(), true
        ));
    }

    public PetUserData withHideOthers(boolean hideOthers) {
        return withPreferences(new Preferences(
                preferences.enabled(), preferences.nickname(), preferences.nicknameVisible(),
                preferences.randomOnRespawn(), preferences.mode(), hideOthers, preferences.explicitMode()
        ));
    }

    /** Equipment identity, independent of delimiters in template IDs. */
    public record Slot(String pet, String name) {
        public Slot {
            pet = pet.toLowerCase(Locale.ROOT);
            name = name.toLowerCase(Locale.ROOT);
            if (pet.isBlank() || name.isBlank() || pet.length() > 128 || name.length() > 32) {
                throw new IllegalArgumentException("Invalid equipment key");
            }
        }
    }

    /** Only items withdrawn from a survival inventory carry a return entitlement. */
    public record Equipment(String bytes, boolean withdrawn, String material) {
        public Equipment {
            Objects.requireNonNull(bytes);
            material = material.toLowerCase(Locale.ROOT);
        }
    }

    public PetUserData withEquipmentForPet(String pet, String name, String bytes) {
        return replace(new Slot(pet, name), new Equipment(bytes, false, ""));
    }

    public PetUserData replace(Slot key, @Nullable Equipment item) {
        var next = new LinkedHashMap<>(customEquipment);
        if (item == null) next.remove(key);
        else next.put(key, item);
        return new PetUserData(uuid, username, selectedPetId, preferences, next);
    }

    public PetUserData withoutEquipmentForPet(String pet) {
        var next = new LinkedHashMap<>(customEquipment);
        next.keySet().removeIf(key -> key.pet().equalsIgnoreCase(pet));
        return new PetUserData(uuid, username, selectedPetId, preferences, next);
    }

    public Map<String, String> equipmentForPet(String petId) {
        Objects.requireNonNull(petId, "petId");
        if (customEquipment.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        customEquipment.forEach((key, item) -> {
            if (key.pet().equalsIgnoreCase(petId)) out.put(key.name(), item.bytes());
        });
        return Collections.unmodifiableMap(out);
    }

    public @Nullable String equipmentForPet(String petId, String name) {
        var value = customEquipment.get(new Slot(petId, name));
        return value == null ? null : value.bytes();
    }

    private PetUserData withPreferences(Preferences nextPrefs) {
        if (preferences.equals(nextPrefs)) return this;
        return new PetUserData(uuid, username, selectedPetId, nextPrefs, customEquipment);
    }

    private static Map<String, Equipment> selectedItems(String id, Map<Slot, Equipment> all) {
        if (all.isEmpty()) return Map.of();
        Map<String, Equipment> items = new LinkedHashMap<>();
        all.forEach((key, value) -> {
            if (key.pet().equalsIgnoreCase(id)) items.put(key.name(), value);
        });
        return Map.copyOf(items);
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) return true;
        if (!(other instanceof PetUserData that)) return false;
        return uuid.equals(that.uuid)
                && username.equals(that.username)
                && selectedPetId.equals(that.selectedPetId)
                && preferences.equals(that.preferences)
                && customEquipment.equals(that.customEquipment);
    }

    @Override
    public int hashCode() {
        return Objects.hash(uuid, username, selectedPetId, preferences, customEquipment);
    }

    @Override
    public String toString() {
        return "PetUserData[uuid=" + uuid + ", username=" + username + ", selectedPetId=" + selectedPetId
                + ", preferences=" + preferences + ", customEquipment=" + customEquipment + "]";
    }
}

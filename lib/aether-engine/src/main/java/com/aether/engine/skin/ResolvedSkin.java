package com.aether.engine.skin;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable signed skin texture payload ({@code textures} base64 value + optional Mojang signature).
 * Preserves {@code signature} so Paper 26.3 {@code PLAYER_HEAD} items and virtual {@code MANNEQUIN}
 * actors pass strict Mojang client signature verification.
 */
public record ResolvedSkin(String value, @Nullable String signature) {

    public static final String TEXTURES_PROPERTY = "textures";

    public ResolvedSkin {
        Objects.requireNonNull(value, "value");
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Skin texture value must not be blank");
        }
        value = trimmed;
        signature = (signature == null || signature.isBlank()) ? null : signature.strip();
    }

    public boolean hasSignature() {
        return signature != null;
    }

    public ProfileProperty toProfileProperty() {
        return new ProfileProperty(TEXTURES_PROPERTY, value, signature);
    }

    /** Materializes a Paper 26.3 {@link ResolvableProfile} carrying this signed texture. */
    public ResolvableProfile toResolvableProfile(@Nullable UUID uuid, @Nullable String name) {
        ResolvableProfile.Builder builder = ResolvableProfile.resolvableProfile();
        if (uuid != null) builder.uuid(uuid);
        if (name != null && !name.isBlank()) builder.name(name);
        builder.addProperty(toProfileProperty());
        return builder.build();
    }

    public ResolvableProfile toResolvableProfile() {
        return toResolvableProfile(null, null);
    }

    /** Applies this skin directly onto {@code stack} via zero-{@code ItemMeta} {@code DataComponentTypes.PROFILE}. */
    public ItemStack applyTo(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        stack.setData(DataComponentTypes.PROFILE, toResolvableProfile());
        return stack;
    }

    /** Builds a fresh {@link Material#PLAYER_HEAD} stack carrying this skin texture. */
    public ItemStack toSkullItem() {
        return applyTo(ItemStack.of(Material.PLAYER_HEAD));
    }

    /** Extracts the live {@code textures} property from an online player's {@link PlayerProfile}. */
    public static Optional<ResolvedSkin> fromPlayer(@Nullable Player player) {
        return player == null ? Optional.empty() : fromProfile(player.getPlayerProfile());
    }

    /** Extracts the {@code textures} property from a Paper {@link PlayerProfile}. */
    public static Optional<ResolvedSkin> fromProfile(@Nullable PlayerProfile profile) {
        if (profile == null) return Optional.empty();
        for (ProfileProperty prop : profile.getProperties()) {
            if (TEXTURES_PROPERTY.equals(prop.getName()) && !prop.getValue().isBlank()) {
                return Optional.of(new ResolvedSkin(prop.getValue(), prop.getSignature()));
            }
        }
        return Optional.empty();
    }

    /** Extracts the {@code textures} property from a Paper {@link ResolvableProfile}. */
    public static Optional<ResolvedSkin> fromResolvableProfile(@Nullable ResolvableProfile profile) {
        if (profile == null) return Optional.empty();
        for (ProfileProperty prop : profile.properties()) {
            if (TEXTURES_PROPERTY.equals(prop.getName()) && !prop.getValue().isBlank()) {
                return Optional.of(new ResolvedSkin(prop.getValue(), prop.getSignature()));
            }
        }
        return Optional.empty();
    }
}

package com.aether.sky.app;

import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/** Resolves localized role, permission flag, and preset display text using single-SSOT fallback rules. */
final class SkyLabels {
    private final SkyRuntime sky;

    SkyLabels(SkyRuntime sky) {
        this.sky = sky;
    }

    String roleName(@Nullable Player p, String role) {
        return IslandPermissions.RESERVED_ROLES.contains(role) ? sky.text(p, "permissions." + role) : role;
    }

    String flagLabel(@Nullable Player viewer, String key) {
        return flagLabel(viewer == null ? sky.config.defaultLocale() : sky.language(viewer.getUniqueId()), key);
    }

    String flagLabel(String locale, String key) {
        String exact = sky.flags.exactCustomLabel(key, locale);
        if (exact != null) return exact;
        String msgKey = "coop".equals(key) ? "access.manage-coop" : "permissions." + key.replace(':', '-');
        if (sky.messages.hasKey(locale, msgKey)) return sky.messages.text(locale, msgKey);
        String fallback = sky.flags.fallbackCustomLabel(key, sky.config.defaultLocale());
        return fallback != null ? fallback : key;
    }

    String presetLabel(@Nullable Player viewer, String worldKey, String presetId) {
        String locale = viewer == null ? sky.config.defaultLocale() : sky.language(viewer.getUniqueId());
        var preset = sky.flags.worldPolicy(worldKey).preset(presetId);
        if (preset != null) {
            String exact = preset.exactLabel(locale);
            if (exact != null) return exact;
        }
        String msgKey = "presets." + presetId + ".name";
        if (sky.messages.hasKey(locale, msgKey)) return sky.messages.text(locale, msgKey);
        if (preset != null) {
            String fallback = preset.fallbackLabel(sky.config.defaultLocale());
            if (fallback != null) return fallback;
        }
        return presetId;
    }

    @Nullable String presetDescription(@Nullable Player viewer, String worldKey, String presetId) {
        String locale = viewer == null ? sky.config.defaultLocale() : sky.language(viewer.getUniqueId());
        var preset = sky.flags.worldPolicy(worldKey).preset(presetId);
        if (preset != null) {
            String exact = preset.exactDescription(locale);
            if (exact != null) return exact;
        }
        String msgKey = "presets." + presetId + ".desc";
        if (sky.messages.hasKey(locale, msgKey)) return sky.messages.text(locale, msgKey);
        return preset == null ? null : preset.fallbackDescription(sky.config.defaultLocale());
    }
}

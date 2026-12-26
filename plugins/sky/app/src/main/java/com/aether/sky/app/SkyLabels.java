package com.aether.sky.app;

import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;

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
        String msgKey = "coop".equals(key) ? "access.manage-coop" : "permissions." + key.replace(':', '-');
        return sky.messages.label(viewer, sky.flags.customLabels(key), msgKey, key);
    }

    String presetLabel(@Nullable Player viewer, String worldKey, String presetId) {
        var preset = sky.flags.worldPolicy(worldKey).preset(presetId);
        return sky.messages.label(viewer, preset == null ? Map.of() : preset.labels(),
                "presets." + presetId + ".name", presetId);
    }

    @Nullable String presetDescription(@Nullable Player viewer, String worldKey, String presetId) {
        var preset = sky.flags.worldPolicy(worldKey).preset(presetId);
        return sky.messages.label(viewer, preset == null ? Map.of() : preset.descriptions(),
                "presets." + presetId + ".desc", null);
    }
}

package com.aether.sky.app.i18n;

import com.aether.engine.text.MessageBundle;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/** Resolves localized template, permission flag, and preset display text using single-SSOT fallback rules. */
public final class SkyLabels {
    private final MessageBundle messages;
    private final IslandPermissions flags;
    private final WorldDirectory worlds;

    public SkyLabels(MessageBundle messages, IslandPermissions flags, WorldDirectory worlds) {
        this.messages = messages;
        this.flags = flags;
        this.worlds = worlds;
    }

    public String worldLabel(@Nullable Player viewer, String raw) {
        var dim = worlds.find(raw);
        String key = dim == null ? raw : dim.key();
        String message = "worlds." + key;
        if (dim != null && !messages.hasKey(message)) message = "worlds." + dim.dim().environment().name();
        return messages.label(viewer, flags.worldPolicy(key).displayNames(), message, key);
    }

    public String origin(Player viewer, PermissionScope scope, PermissionScope.Result result) {
        String template = templateName(viewer, scope.worldLayers().name());
        String source = messages.text(viewer, "access.from-" + result.source(), template);
        return result.parent().isEmpty() ? source : messages.text(viewer, "access.parent", flagLabel(viewer, result.parent()), source);
    }

    public String templateName(@Nullable Player p, IslandData data, String template) {
        return templateName(p, PermissionTemplate.SYSTEM.contains(template) ? template : data.requireTemplate(template).name());
    }

    public String templateName(@Nullable Player p, String template) {
        return messages.label(p, Map.of(), "permissions.templates." + template, template);
    }

    public String flagLabel(@Nullable Player viewer, String key) {
        String msgKey = "permissions." + key.replace(':', '-');
        return messages.label(viewer, flags.customLabels(key), msgKey, key);
    }

    public String presetLabel(@Nullable Player viewer, String worldKey, String presetId) {
        var preset = flags.worldPolicy(worldKey).preset(presetId);
        return messages.label(viewer, preset == null ? Map.of() : preset.labels(),
                "presets." + presetId + ".name", presetId);
    }

    public @Nullable String presetDescription(@Nullable Player viewer, String worldKey, String presetId) {
        var preset = flags.worldPolicy(worldKey).preset(presetId);
        return messages.label(viewer, preset == null ? Map.of() : preset.descriptions(),
                "presets." + presetId + ".desc", null);
    }
}

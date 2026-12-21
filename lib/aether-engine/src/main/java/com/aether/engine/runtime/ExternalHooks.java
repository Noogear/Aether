package com.aether.engine.runtime;

import org.bukkit.Bukkit;

/**
 * Single authoritative runtime availability probe for the confirmed soft-integrated external
 * plugins (zero reflection, safe in headless unit tests where {@code Bukkit.getServer()} is null).
 */
public enum ExternalHooks {
    CRAFT_ENGINE("CraftEngine"),
    PLACEHOLDER_API("PlaceholderAPI"),
    LUCK_PERMS("LuckPerms"),
    BLUE_MAP("BlueMap"),
    VAULT("Vault"),
    SKINS_RESTORER("SkinsRestorer");

    private final String pluginName;

    ExternalHooks(String pluginName) {
        this.pluginName = pluginName;
    }

    public String pluginName() {
        return pluginName;
    }

    public boolean isEnabled() {
        return Bukkit.getServer() != null && Bukkit.getPluginManager().isPluginEnabled(pluginName);
    }
}

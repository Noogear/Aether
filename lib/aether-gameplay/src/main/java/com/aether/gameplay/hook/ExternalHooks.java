package com.aether.gameplay.hook;

import org.bukkit.Bukkit;

/**
 * Unified runtime availability checks for the five confirmed external plugins (zero reflection).
 */
public enum ExternalHooks {
    CRAFT_ENGINE("CraftEngine"),
    PLACEHOLDER_API("PlaceholderAPI"),
    LUCK_PERMS("LuckPerms"),
    BLUE_MAP("BlueMap"),
    VAULT("Vault");

    private final String pluginName;

    ExternalHooks(String pluginName) {
        this.pluginName = pluginName;
    }

    public String pluginName() {
        return pluginName;
    }

    public boolean isEnabled() {
        return Bukkit.getPluginManager().isPluginEnabled(pluginName);
    }
}

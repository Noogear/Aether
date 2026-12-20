package com.aether.engine.item;

import net.kyori.adventure.key.Key;
import net.momirealms.craftengine.bukkit.api.CraftEngineItems;
import net.momirealms.craftengine.bukkit.item.BukkitItemDefinition;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Classloader-isolated soft bridge to CraftEngine 26.10 (never loaded unless CraftEngine is enabled).
 */
final class CraftEngineItemBridge {

    private CraftEngineItemBridge() {}

    static @Nullable ItemStack buildItem(String id, @Nullable Player contextPlayer) {
        BukkitItemDefinition definition = CraftEngineItems.byId(id);
        if (definition == null) {
            return null;
        }
        return contextPlayer != null ? definition.buildBukkitItem(contextPlayer) : definition.buildBukkitItem();
    }

    static @Nullable Key customItemKey(ItemStack stack) {
        var ceKey = CraftEngineItems.getCustomItemId(stack);
        if (ceKey == null) {
            return null;
        }
        return Key.key(ceKey.namespace(), ceKey.value());
    }

    static boolean isCustomItem(ItemStack stack) {
        return CraftEngineItems.isCustomItem(stack);
    }
}

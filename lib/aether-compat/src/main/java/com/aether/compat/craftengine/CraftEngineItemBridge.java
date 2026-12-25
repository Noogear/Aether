package com.aether.compat.craftengine;

import net.kyori.adventure.key.Key;
import net.momirealms.craftengine.bukkit.api.CraftEngineItems;
import net.momirealms.craftengine.bukkit.item.BukkitItemDefinition;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

/**
 * Classloader-isolated CraftEngine custom item bridge
 * (never loaded unless CraftEngine is enabled).
 */
final class CraftEngineItemBridge {

    private CraftEngineItemBridge() {}

    static boolean isValidItemId(@Nullable String id) {
        if (id == null || id.isBlank()) return false;
        return id.indexOf(':') >= 0
                ? Key.parseable(id)
                : Key.parseable(CraftEngineCompatModule.NAMESPACE + ":" + id);
    }

    static @Nullable ItemStack buildItem(String id, @Nullable Player contextPlayer) {
        if (!isValidItemId(id)) return null;
        BukkitItemDefinition definition;
        if (id.indexOf(':') >= 0) {
            Key parsed = Key.key(id);
            definition = CraftEngineItems.byId(
                    net.momirealms.craftengine.core.util.Key.of(parsed.namespace(), parsed.value())
            );
        } else {
            definition = CraftEngineItems.byId(id);
        }
        if (definition == null) return null;
        return contextPlayer != null ? definition.buildBukkitItem(contextPlayer) : definition.buildBukkitItem();
    }

    static @Nullable Key customItemKey(ItemStack stack) {
        var ceKey = CraftEngineItems.getCustomItemId(stack);
        return ceKey != null ? Key.key(ceKey.namespace(), ceKey.value()) : null;
    }

    static Set<String> loadedItemIds() {
        var loaded = CraftEngineItems.loadedItems();
        if (loaded.isEmpty()) return Set.of();
        Set<String> out = new HashSet<>(loaded.size());
        for (var ceKey : loaded.keySet()) {
            out.add(ceKey.namespace() + ":" + ceKey.value());
        }
        return Set.copyOf(out);
    }
}

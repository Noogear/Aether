package com.aether.compat.craftengine;

import com.aether.engine.text.SpriteRef;
import com.aether.engine.text.VanillaSpriteTable;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.momirealms.craftengine.bukkit.api.CraftEngineImages;
import net.momirealms.craftengine.bukkit.api.CraftEngineItems;
import net.momirealms.craftengine.bukkit.item.BukkitItemDefinition;
import net.momirealms.craftengine.core.font.BitmapImage;
import net.momirealms.craftengine.core.font.Image;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Classloader-isolated CraftEngine custom item bridge
 * (never loaded unless CraftEngine is enabled).
 */
final class CraftEngineItemBridge {

    private CraftEngineItemBridge() {}

    static boolean isValidItemId(String id) {
        if (id.isBlank()) return false;
        return id.indexOf(':') >= 0
                ? Key.parseable(id)
                : Key.parseable(CraftEngineCompatModule.NAMESPACE + ":" + id);
    }

    private static @Nullable BukkitItemDefinition definition(String id) {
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
        return definition;
    }

    static com.aether.engine.item.CustomItemProvider.@Nullable CraftingRemainder craftingRemainder(String id) {
        var definition = definition(id);
        if (definition == null || !(definition.settings().craftRemainder()
                instanceof net.momirealms.craftengine.core.item.recipe.remainder.FixedCraftRemainder fixed)) return null;
        var input = definition.buildItem(net.momirealms.craftengine.core.item.ItemBuildContext.empty(), 1);
        var output = fixed.remainder(definition.id(), input);
        if (output == null || output.isEmpty() || output.count() < 1) return null;
        var key = output.id();
        String canonical = key.namespace().equals("minecraft") ? key.toString() : CraftEngineCompatModule.NAMESPACE + ":" + key;
        return new com.aether.engine.item.CustomItemProvider.CraftingRemainder(canonical, output.count());
    }

    static @Nullable ItemStack buildItem(String id, @Nullable Player contextPlayer) {
        var definition = definition(id);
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

    static @Nullable Component resolveSprite(String localId, CraftEnginePackScanner scanner) {
        if (!isValidItemId(localId)) return null;
        net.momirealms.craftengine.core.util.Key ceKey = toCeKey(localId);
        if (ceKey == null) return null;

        // 1. Dedicated CraftEngine BitmapImage glyph matching this item ID
        Image img = CraftEngineImages.byId(ceKey);
        if (img instanceof BitmapImage bi && bi.rows() > 0 && bi.columns() > 0) {
            int cp = bi.codepointAt(0, 0);
            Key fontKey = Key.key(bi.font().namespace(), bi.font().value());
            return Component.text(Character.toString(cp))
                    .font(fontKey)
                    .decoration(TextDecoration.BOLD, false);
        }

        // 2. Auto-extracted pre-built model texture sprite from CraftEngine generated resource pack
        String canonical = (ceKey.namespace() + ":" + ceKey.value()).toLowerCase(Locale.ROOT);
        Component extracted = scanner.findItemSpriteComponent(canonical);
        if (extracted != null) return extracted;

        // 3. Fallback to CraftEngine item definition's clientBoundMaterial
        BukkitItemDefinition def = CraftEngineItems.byId(ceKey);
        if (def != null && def.clientBoundMaterial() != null) {
            return VanillaSpriteTable.resolveComponentById(def.clientBoundMaterial().value());
        }
        return null;
    }

    static net.momirealms.craftengine.core.util.@Nullable Key toCeKey(String raw) {
        String id = raw.strip();
        if (id.isEmpty()) return null;
        int colon = id.indexOf(':');
        if (colon > 0 && colon < id.length() - 1) {
            if (!Key.parseable(id)) return null;
            Key k = Key.key(id);
            return net.momirealms.craftengine.core.util.Key.of(k.namespace(), k.value());
        }
        String qualified = CraftEngineCompatModule.NAMESPACE + ":" + id;
        if (!Key.parseable(qualified)) return null;
        Key k = Key.key(qualified);
        return net.momirealms.craftengine.core.util.Key.of(k.namespace(), k.value());
    }
}

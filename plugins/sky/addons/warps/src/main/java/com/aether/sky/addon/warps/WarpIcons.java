package com.aether.sky.addon.warps;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.sky.api.SkyProblem;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.regex.Pattern;

/** Only stable item identifiers are persisted. The held stack's inventory and custom data never enter the directory. */
record WarpIcons(ItemRegistry items, SkinService skins) {
    private static final Pattern PLAYER_NAME = Pattern.compile("[a-zA-Z0-9_]{1,16}");

    String checked(Player actor, String raw, WarpConfig.Directory rules) {
        String token = raw.strip();
        if (token.isBlank() || token.equals("-")) return "";
        if (token.equalsIgnoreCase("hand")) {
            ItemStack stack = actor.getInventory().getItemInMainHand();
            require(stack.getType(), rules);
            String id = items.identify(stack);
            return id == null ? stack.getType().name() : "item:" + id;
        }
        if (token.regionMatches(true, 0, "head:", 0, 5)) {
            require(Material.PLAYER_HEAD, rules);
            String name = token.substring(5);
            if (!PLAYER_NAME.matcher(name).matches()) throw new SkyProblem("addons.warp-icon");
            return "head:" + name;
        }
        Material mat = Material.matchMaterial(token);
        require(mat, rules);
        return java.util.Objects.requireNonNull(mat).name();
    }

    private static void require(@Nullable Material mat, WarpConfig.Directory rules) {
        if (mat == null || mat == Material.AIR || !mat.isItem() || rules.blacklist().contains(mat)) {
            throw new SkyProblem("addons.warp-icon");
        }
    }

    ItemFactory build(Player viewer, Warp.Listing listing, WarpConfig.Directory rules) {
        String id = listing.icon();
        if (id.isEmpty()) return ItemFactory.of(rules.categories().getOrDefault(listing.category(), Material.ENDER_PEARL));
        if (id.startsWith("head:") && !rules.blacklist().contains(Material.PLAYER_HEAD)) {
            String name = id.substring(5);
            if (!PLAYER_NAME.matcher(name).matches()) return ItemFactory.of(Material.ENDER_PEARL);
            var head = ItemFactory.of(Material.PLAYER_HEAD).skullProfile(null, name, null).build();
            skins.resolveSync(SkinSource.named(name), null).ifPresent(skin -> skin.applyTo(head));
            return ItemFactory.of(head);
        }
        if (id.startsWith("item:")) {
            var custom = items.build(id.substring(5), viewer);
            if (custom != null && !custom.isEmpty() && !rules.blacklist().contains(custom.getType())) return ItemFactory.of(custom).amount(1);
        } else if (!id.startsWith("head:")) {
            return ItemFactory.of(material(id, rules));
        }
        return ItemFactory.of(Material.ENDER_PEARL);
    }

    static Material material(String id, WarpConfig.Directory rules) {
        var mat = Material.matchMaterial(id);
        if (mat == null || mat == Material.AIR || rules.blacklist().contains(mat) || !mat.isItem()) return Material.ENDER_PEARL;
        return mat;
    }
}

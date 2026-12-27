package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.ItemSpriteLookup;
import com.aether.engine.text.SpriteRef;
import com.aether.engine.text.VanillaSpriteTable;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.object.ObjectContents;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Three-tier offline deterministic resolver converting {@link ItemStack}s, material names, and
 * custom item identifiers into native MC 26.3 Adventure {@link Component} icons ({@code <sprite>},
 * {@code <head>}, or custom font glyph):
 * <ol>
 *   <li>{@link CustomItemProvider#resolveSprite(String, ItemStack)} SPI via {@link ItemRegistry};</li>
 *   <li>Paper DataComponents ({@code PROFILE} on {@code PLAYER_HEAD} and custom {@code ITEM_MODEL});</li>
 *   <li>Optional local overrides followed by {@link VanillaSpriteTable} (MC 26.3 offline TSV).</li>
 * </ol>
 */
@ThreadSafe
public final class ItemSpriteResolver implements ItemSpriteLookup {

    private final @Nullable ItemRegistry items;
    private volatile Map<Material, Component> overrideComponents = Map.of();

    public ItemSpriteResolver(@Nullable ItemRegistry items) {
        this.items = items;
    }

    /** Reloads optional local {@code MATERIAL<TAB>atlas<TAB>sprite} overrides from {@code file}. */
    public void reloadOverrides(Path file) {
        Objects.requireNonNull(file, "file");
        setOverrides(VanillaSpriteTable.loadOverrides(file));
    }

    /** Replaces the in-memory local material sprite override table. */
    public void setOverrides(Map<Material, SpriteRef> table) {
        Objects.requireNonNull(table, "table");
        if (table.isEmpty()) {
            this.overrideComponents = Map.of();
            return;
        }
        EnumMap<Material, Component> built = new EnumMap<>(Material.class);
        for (var entry : table.entrySet()) {
            built.put(entry.getKey(), entry.getValue().toComponent());
        }
        this.overrideComponents = Collections.unmodifiableMap(built);
    }

    /** Resolves an {@link ItemStack} with optional pre-identified {@code customId} to a native icon component. */
    public @Nullable Component resolve(ItemStack stack, @Nullable String customId) {
        return resolveInternal(stack, customId, items, overrideComponents);
    }

    @Override
    public @Nullable Component resolveItemSprite(String id) {
        return resolveIdInternal(id, items, overrideComponents);
    }

    /** Resolves an {@link ItemStack} using the hub-registered {@link ItemSpriteResolver} when installed. */
    public static @Nullable Component resolve(
            ItemStack stack, @Nullable String customId, @Nullable ItemRegistry items
    ) {
        Objects.requireNonNull(stack, "stack");
        ItemSpriteResolver shared = AetherServiceHub.find(ItemSpriteResolver.class);
        Map<Material, Component> localOverrides = shared != null ? shared.overrideComponents : Map.of();
        ItemRegistry reg = items != null ? items : (shared != null ? shared.items : null);
        return resolveInternal(stack, customId, reg, localOverrides);
    }

    /** Resolves a vanilla material token or namespaced custom item ID using hub overrides when installed. */
    public static @Nullable Component resolveId(String id, @Nullable ItemRegistry items) {
        Objects.requireNonNull(id, "id");
        ItemSpriteResolver shared = AetherServiceHub.find(ItemSpriteResolver.class);
        Map<Material, Component> localOverrides = shared != null ? shared.overrideComponents : Map.of();
        ItemRegistry reg = items != null ? items : (shared != null ? shared.items : null);
        return resolveIdInternal(id, reg, localOverrides);
    }

    /** Builds a native Adventure player-head {@link Component} with outer hat layer for {@code player}. */
    public static Component playerHead(Player player) {
        Objects.requireNonNull(player, "player");
        return playerHead(player.getUniqueId());
    }

    /** Builds a native Adventure player-head {@link Component} with outer hat layer for {@code uuid}. */
    public static Component playerHead(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
        return Component.object(ObjectContents.playerHead().id(uuid).hat(true).build());
    }

    /** Builds a native Adventure player-head {@link Component} with outer hat layer for {@code name}. */
    public static Component playerHead(String name) {
        Objects.requireNonNull(name, "name");
        return Component.object(ObjectContents.playerHead().name(name).hat(true).build());
    }

    private static @Nullable Component resolveInternal(
            ItemStack stack,
            @Nullable String customId,
            @Nullable ItemRegistry items,
            Map<Material, Component> overrides
    ) {
        if (stack.isEmpty()) return null;
        Material type = stack.getType();
        if (isAir(type)) return null;

        // Tier 1: Custom item provider SPI
        if (items != null) {
            String resolvedCustomId = (customId != null && !customId.isEmpty()) ? customId : items.identify(stack);
            if (resolvedCustomId != null && !resolvedCustomId.isEmpty()) {
                Component fromProvider = items.resolveSprite(resolvedCustomId, stack);
                if (fromProvider != null) return fromProvider;
            }
        }

        // Tier 2: Paper DataComponents (PLAYER_HEAD profile + non-default ITEM_MODEL)
        Component fromComponents = resolveFromDataComponents(stack, type, overrides);
        if (fromComponents != null) return fromComponents;

        // Tier 3: Local override table -> MC 26.3 bundled offline cached component
        return resolveMaterialComponent(type, overrides);
    }

    private static @Nullable Component resolveFromDataComponents(
            ItemStack stack, Material type, Map<Material, Component> overrides
    ) {
        if (type == Material.PLAYER_HEAD) {
            ResolvableProfile profile = stack.getData(DataComponentTypes.PROFILE);
            if (profile != null) {
                return Component.object(ObjectContents.playerHead().skin(profile).hat(true).build());
            }
        }
        Key itemModel = stack.getData(DataComponentTypes.ITEM_MODEL);
        if (itemModel != null && !itemModel.equals(type.key())) {
            return resolveModelKey(itemModel, overrides);
        }
        return null;
    }

    private static @Nullable Component resolveModelKey(Key modelKey, Map<Material, Component> overrides) {
        if ("minecraft".equals(modelKey.namespace())) {
            Component comp = resolveVanillaToken(modelKey.value(), overrides);
            if (comp != null) return comp;
            return new SpriteRef(SpriteRef.ATLAS_ITEMS, Key.key("minecraft", "item/" + modelKey.value())).toComponent();
        }
        String value = modelKey.value();
        String spritePath = value.indexOf('/') >= 0 ? value : "item/" + value;
        return new SpriteRef(SpriteRef.ATLAS_ITEMS, Key.key(modelKey.namespace(), spritePath)).toComponent();
    }

    private static @Nullable Component resolveIdInternal(
            String rawId, @Nullable ItemRegistry items, Map<Material, Component> overrides
    ) {
        String id = rawId.strip();
        if (id.isEmpty()) return null;
        int colon = id.indexOf(':');
        boolean isCustom = colon > 0 && !id.regionMatches(true, 0, "minecraft:", 0, 10);
        if (isCustom && items != null) {
            Component spi = items.resolveSprite(id, null);
            if (spi != null) return spi;
            if (Bukkit.getServer() != null) {
                ItemStack built = items.build(id, null);
                if (built != null && !built.isEmpty()) {
                    return resolveInternal(built, id, items, overrides);
                }
            }
            return null;
        }
        String token = colon > 0 ? id.substring(colon + 1) : id;
        return resolveVanillaToken(token, overrides);
    }

    private static @Nullable Component resolveVanillaToken(String token, Map<Material, Component> overrides) {
        if (!overrides.isEmpty()) {
            Material mat = VanillaSpriteTable.matchMaterial(token);
            if (mat != null) {
                Component ov = overrides.get(mat);
                if (ov != null) return ov;
            }
        }
        return VanillaSpriteTable.resolveComponentById(token);
    }

    private static @Nullable Component resolveMaterialComponent(Material type, Map<Material, Component> overrides) {
        Component ov = overrides.get(type);
        return ov != null ? ov : VanillaSpriteTable.resolveComponent(type);
    }

    private static boolean isAir(Material type) {
        return type == Material.AIR || type == Material.CAVE_AIR || type == Material.VOID_AIR;
    }
}

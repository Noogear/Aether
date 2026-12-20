package com.aether.engine.item;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Zero-{@code ItemMeta} fluent item builder powered by Paper 26.3 {@link DataComponentTypes},
 * NMS {@code DataComponents.CUSTOM_DATA}, Adventure {@link Component}/{@link Key}, and CraftEngine 26.10.
 */
public final class ItemFactory {

    private ItemStack stack;

    private ItemFactory(ItemStack stack) {
        this.stack = Objects.requireNonNull(stack, "stack");
    }

    public static ItemFactory of(Material material) {
        return new ItemFactory(ItemStack.of(Objects.requireNonNull(material, "material")));
    }

    public static ItemFactory of(ItemStack base) {
        return new ItemFactory(Objects.requireNonNull(base, "base").clone());
    }

    /**
     * Resolves a CraftEngine 26.10 custom item by id (e.g. {@code "aether:ruby_sword"}), falling back
     * gracefully to {@code fallback} when CraftEngine is absent or the id is not registered.
     */
    public static ItemFactory ofCraftEngine(String id, @Nullable Player player, Material fallback) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(fallback, "fallback");
        if (ItemFastOps.isCraftEngineEnabled()) {
            ItemStack custom = CraftEngineItemBridge.buildItem(id, player);
            if (custom != null) {
                return new ItemFactory(custom);
            }
        }
        return of(fallback);
    }

    /** Adventure {@link Key} overload for {@link #ofCraftEngine(String, Player, Material)}. */
    public static ItemFactory ofCraftEngine(Key id, @Nullable Player player, Material fallback) {
        return ofCraftEngine(Objects.requireNonNull(id, "id").asString(), player, fallback);
    }

    public ItemFactory amount(int count) {
        stack.setAmount(Math.max(1, count));
        return this;
    }

    /** Sets display name via {@code DataComponentTypes.CUSTOM_NAME}, clearing default Minecraft italics. */
    public ItemFactory name(Component component) {
        stack.setData(DataComponentTypes.CUSTOM_NAME, stripDefaultItalic(component));
        return this;
    }

    /** Sets lore lines via {@code DataComponentTypes.LORE}, clearing default italics on each line. */
    public ItemFactory lore(List<? extends Component> lines) {
        List<Component> normalized = new ArrayList<>(lines.size());
        for (int i = 0, n = lines.size(); i < n; i++) {
            normalized.add(stripDefaultItalic(lines.get(i)));
        }
        stack.setData(DataComponentTypes.LORE, ItemLore.lore(normalized));
        return this;
    }

    public ItemFactory lore(Component... lines) {
        return lore(List.of(lines));
    }

    public ItemFactory glint(boolean glowing) {
        stack.setData(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, glowing);
        return this;
    }

    public ItemFactory itemModel(Key modelKey) {
        stack.setData(DataComponentTypes.ITEM_MODEL, Objects.requireNonNull(modelKey, "modelKey"));
        return this;
    }

    public ItemFactory hideTooltip(boolean hidden) {
        stack.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(hidden).build());
        return this;
    }

    public ItemFactory customTag(String key, String value) {
        this.stack = ItemFastOps.writeCustomString(this.stack, key, value);
        return this;
    }

    public ItemStack build() {
        return stack;
    }

    private static Component stripDefaultItalic(Component component) {
        return component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}

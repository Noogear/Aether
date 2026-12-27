package com.aether.engine.item;

import com.aether.engine.text.TextParams;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Package-private {@link TextParams} view reading {@code item.*} properties via Paper DataComponents. */
final class PrototypeItemParams implements TextParams {

    private final ItemStack base;
    private final String customId;
    private final @Nullable ItemRegistry items;
    private @Nullable List<Component> cachedLore;
    private @Nullable Component cachedSprite;
    private boolean spriteResolved;

    PrototypeItemParams(ItemStack base, String customId, @Nullable ItemRegistry items) {
        this.base = base;
        this.customId = customId;
        this.items = items;
    }

    @Override
    public @Nullable String string(String key) {
        if (!key.startsWith("item.")) return null;
        return switch (key) {
            case "item.name" -> PlainTextComponentSerializer.plainText().serialize(resolveName());
            case "item.has_lore" -> String.valueOf(!loreLines().isEmpty());
            case "item.lore_count" -> String.valueOf(loreLines().size());
            case "item.material" -> base.getType().name();
            case "item.amount" -> String.valueOf(base.getAmount());
            case "item.custom_id" -> customId;
            default -> null;
        };
    }

    @Override
    public @Nullable Component component(String key) {
        if ("item.name".equals(key)) return resolveName();
        if ("item.sprite".equals(key)) {
            if (!spriteResolved) {
                cachedSprite = ItemSpriteResolver.resolve(base, customId.isEmpty() ? null : customId, items);
                spriteResolved = true;
            }
            return cachedSprite;
        }
        return null;
    }

    private Component resolveName() {
        Component custom = base.getData(DataComponentTypes.CUSTOM_NAME);
        if (custom != null) return custom;
        Component itemName = base.getData(DataComponentTypes.ITEM_NAME);
        return itemName != null ? itemName : Component.translatable(base.translationKey());
    }

    @Override
    public @Nullable List<Component> lines(String key) {
        return "item.lore".equals(key) ? loreLines() : null;
    }

    private List<Component> loreLines() {
        List<Component> lines = cachedLore;
        if (lines == null) {
            ItemLore lore = base.getData(DataComponentTypes.LORE);
            lines = lore != null ? lore.lines() : List.of();
            cachedLore = lines;
        }
        return lines;
    }
}

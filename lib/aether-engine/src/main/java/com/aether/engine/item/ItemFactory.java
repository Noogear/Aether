package com.aether.engine.item;

import com.aether.engine.runtime.ExternalHooks;
import com.destroystokyo.paper.profile.ProfileProperty;
import io.papermc.paper.datacomponent.DataComponentType;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.CustomModelData;
import io.papermc.paper.datacomponent.item.DyedItemColor;
import io.papermc.paper.datacomponent.item.ItemArmorTrim;
import io.papermc.paper.datacomponent.item.ItemAttributeModifiers;
import io.papermc.paper.datacomponent.item.ItemEnchantments;
import io.papermc.paper.datacomponent.item.ItemLore;
import io.papermc.paper.datacomponent.item.PotionContents;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import io.papermc.paper.datacomponent.item.UseCooldown;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemRarity;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import org.bukkit.persistence.PersistentDataContainer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Zero-{@code ItemMeta} fluent item builder covering Paper 26.3 {@link DataComponentTypes},
 * native {@link PersistentDataContainer} edits, NMS {@code CUSTOM_DATA}, Adventure {@link Component}/{@link Key},
 * and CraftEngine 26.10 custom items.
 */
public final class ItemFactory {

    private ItemStack stack;

    private ItemFactory(ItemStack stack) {
        this.stack = Objects.requireNonNull(stack, "stack");
    }

    public static ItemFactory of(Material material) {
        return new ItemFactory(ItemStack.of(Objects.requireNonNull(material, "material")));
    }

    public static ItemFactory of(Material material, int amount) {
        return new ItemFactory(ItemStack.of(Objects.requireNonNull(material, "material"), Math.max(1, amount)));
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
        if (ExternalHooks.CRAFT_ENGINE.isEnabled()) {
            ItemStack custom = CraftEngineItemBridge.buildItem(id, player);
            if (custom != null) return new ItemFactory(custom);
        }
        return of(fallback);
    }

    public ItemFactory amount(int count) {
        stack.setAmount(Math.max(1, count));
        return this;
    }

    /** Sets display name via {@code DataComponentTypes.CUSTOM_NAME}, clearing default Minecraft italics. */
    public ItemFactory name(Component component) {
        stack.setData(DataComponentTypes.CUSTOM_NAME, stripDefaultItalic(Objects.requireNonNull(component, "component")));
        return this;
    }

    /** Sets base item name via {@code DataComponentTypes.ITEM_NAME} (not italicized by vanilla anvil rules). */
    public ItemFactory itemName(Component component) {
        stack.setData(DataComponentTypes.ITEM_NAME, Objects.requireNonNull(component, "component"));
        return this;
    }

    /** Sets lore lines via {@code DataComponentTypes.LORE}, clearing default italics on each line. */
    public ItemFactory lore(List<? extends Component> lines) {
        Objects.requireNonNull(lines, "lines");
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

    public ItemFactory tooltipStyle(Key styleKey) {
        stack.setData(DataComponentTypes.TOOLTIP_STYLE, Objects.requireNonNull(styleKey, "styleKey"));
        return this;
    }

    public ItemFactory hideTooltip(boolean hidden) {
        stack.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(hidden).build());
        return this;
    }

    public ItemFactory tooltipDisplay(boolean hideTooltip, DataComponentType... hiddenComponents) {
        TooltipDisplay.Builder builder = TooltipDisplay.tooltipDisplay().hideTooltip(hideTooltip);
        if (hiddenComponents.length > 0) builder.addHiddenComponents(hiddenComponents);
        stack.setData(DataComponentTypes.TOOLTIP_DISPLAY, builder.build());
        return this;
    }

    public ItemFactory customModelData(Consumer<CustomModelData.Builder> configurator) {
        CustomModelData.Builder builder = CustomModelData.customModelData();
        Objects.requireNonNull(configurator, "configurator").accept(builder);
        stack.setData(DataComponentTypes.CUSTOM_MODEL_DATA, builder.build());
        return this;
    }

    public ItemFactory maxStackSize(int maxStack) {
        stack.setData(DataComponentTypes.MAX_STACK_SIZE, Math.max(1, Math.min(99, maxStack)));
        return this;
    }

    public ItemFactory damage(int damage) {
        stack.setData(DataComponentTypes.DAMAGE, Math.max(0, damage));
        return this;
    }

    public ItemFactory maxDamage(int maxDamage) {
        stack.setData(DataComponentTypes.MAX_DAMAGE, Math.max(1, maxDamage));
        return this;
    }

    public ItemFactory unbreakable(boolean unbreakable) {
        if (unbreakable) stack.setData(DataComponentTypes.UNBREAKABLE);
        else stack.unsetData(DataComponentTypes.UNBREAKABLE);
        return this;
    }

    public ItemFactory rarity(ItemRarity rarity) {
        stack.setData(DataComponentTypes.RARITY, Objects.requireNonNull(rarity, "rarity"));
        return this;
    }

    public ItemFactory enchant(Enchantment enchantment, int level) {
        Objects.requireNonNull(enchantment, "enchantment");
        return enchantments(Map.of(enchantment, level));
    }

    public ItemFactory enchantments(Map<Enchantment, Integer> enchants) {
        Objects.requireNonNull(enchants, "enchants");
        ItemEnchantments existing = stack.getData(DataComponentTypes.ENCHANTMENTS);
        Map<Enchantment, Integer> merged = existing != null
                ? new LinkedHashMap<>(existing.enchantments())
                : new LinkedHashMap<>(enchants.size());
        merged.putAll(enchants);
        stack.setData(DataComponentTypes.ENCHANTMENTS, ItemEnchantments.itemEnchantments(merged));
        return this;
    }

    public ItemFactory storedEnchantments(Map<Enchantment, Integer> enchants) {
        stack.setData(DataComponentTypes.STORED_ENCHANTMENTS,
                ItemEnchantments.itemEnchantments(Objects.requireNonNull(enchants, "enchants")));
        return this;
    }

    public ItemFactory dyedColor(Color color) {
        stack.setData(DataComponentTypes.DYED_COLOR, DyedItemColor.dyedItemColor(Objects.requireNonNull(color, "color")));
        return this;
    }

    public ItemFactory potion(Consumer<PotionContents.Builder> configurator) {
        PotionContents.Builder builder = PotionContents.potionContents();
        Objects.requireNonNull(configurator, "configurator").accept(builder);
        stack.setData(DataComponentTypes.POTION_CONTENTS, builder.build());
        return this;
    }

    public ItemFactory attributeModifiers(Consumer<ItemAttributeModifiers.Builder> configurator) {
        ItemAttributeModifiers.Builder builder = ItemAttributeModifiers.itemAttributes();
        Objects.requireNonNull(configurator, "configurator").accept(builder);
        stack.setData(DataComponentTypes.ATTRIBUTE_MODIFIERS, builder.build());
        return this;
    }

    public ItemFactory trim(ArmorTrim armorTrim) {
        stack.setData(DataComponentTypes.TRIM, ItemArmorTrim.itemArmorTrim(Objects.requireNonNull(armorTrim, "armorTrim")).build());
        return this;
    }

    /** Configures a player head profile via Paper 26.3 {@code DataComponentTypes.PROFILE} (zero reflection). */
    public ItemFactory skullProfile(@Nullable UUID uuid, @Nullable String name, @Nullable String base64Texture) {
        ResolvableProfile.Builder builder = ResolvableProfile.resolvableProfile();
        if (uuid != null) builder.uuid(uuid);
        if (name != null && !name.isBlank()) builder.name(name);
        if (base64Texture != null && !base64Texture.isBlank()) {
            builder.addProperty(new ProfileProperty("textures", base64Texture));
        }
        stack.setData(DataComponentTypes.PROFILE, builder.build());
        return this;
    }

    public ItemFactory useCooldown(float seconds, @Nullable Key cooldownGroup) {
        UseCooldown.Builder builder = UseCooldown.useCooldown(Math.max(0.05F, seconds));
        if (cooldownGroup != null) builder.cooldownGroup(cooldownGroup);
        stack.setData(DataComponentTypes.USE_COOLDOWN, builder.build());
        return this;
    }

    public ItemFactory customTag(String key, String value) {
        this.stack = ItemFastOps.updateCustomData(this.stack, w -> w.putString(key, value));
        return this;
    }

    /** Mutates the item's {@link PersistentDataContainer} in-place via Paper 26.3 zero-{@code ItemMeta} API. */
    public ItemFactory editPersistentData(Consumer<PersistentDataContainer> editor) {
        stack.editPersistentDataContainer(Objects.requireNonNull(editor, "editor"));
        return this;
    }

    public ItemStack build() {
        return stack;
    }

    private static Component stripDefaultItalic(Component component) {
        return component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}

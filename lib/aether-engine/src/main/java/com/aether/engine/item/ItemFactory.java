package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.engine.runtime.AetherServiceHub;
import com.destroystokyo.paper.profile.ProfileProperty;
import io.papermc.paper.datacomponent.DataComponentType;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemEnchantments;
import io.papermc.paper.datacomponent.item.ItemLore;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Lean zero-{@code ItemMeta} fluent item builder providing direct access to all 110+ Paper 26.3
 * {@link DataComponentTypes} via {@link #set}/{@link #unset}/{@link #reset}, Mojang Codec raw
 * component patches/export, italic-stripped text helpers, NMS {@code CUSTOM_DATA} tags, and
 * pluggable {@link ItemRegistry} custom items.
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

    /** Resolves a custom item via the hosted {@link ItemRegistry} (e.g. {@code "ce:aether:ruby"}), falling back to {@code fallback}. */
    public static ItemFactory ofCustom(String customItemId, @Nullable Player viewer, Material fallback) {
        return ofCustom(AetherServiceHub.find(ItemRegistry.class), customItemId, viewer, fallback);
    }

    /** Resolves a custom item via an explicit {@link ItemRegistry}, falling back to {@code fallback}. */
    public static ItemFactory ofCustom(
            @Nullable ItemRegistry registry, String customItemId, @Nullable Player viewer, Material fallback
    ) {
        Objects.requireNonNull(customItemId, "customItemId");
        Objects.requireNonNull(fallback, "fallback");
        if (registry != null) {
            ItemStack custom = registry.build(customItemId, viewer);
            if (custom != null) return new ItemFactory(custom);
        }
        return of(fallback);
    }

    public ItemFactory amount(int count) { stack.setAmount(Math.max(1, count)); return this; }

    /** Sets any valued Paper 26.3 {@link DataComponentType} (covering all 110+ vanilla components). */
    public <T> ItemFactory set(DataComponentType.Valued<T> type, T value) {
        stack.setData(Objects.requireNonNull(type, "type"), Objects.requireNonNull(value, "value"));
        return this;
    }

    /** Sets any unit/flag Paper 26.3 {@link DataComponentType.NonValued} (e.g. {@code UNBREAKABLE}, {@code GLIDER}). */
    public ItemFactory set(DataComponentType.NonValued type) {
        stack.setData(Objects.requireNonNull(type, "type"));
        return this;
    }

    /** Explicitly removes a component (including default prototype components such as {@code ATTRIBUTE_MODIFIERS}). */
    public ItemFactory unset(DataComponentType type) {
        stack.unsetData(Objects.requireNonNull(type, "type"));
        return this;
    }

    /** Resets a component back to the material's vanilla prototype default. */
    public ItemFactory reset(DataComponentType type) {
        stack.resetData(Objects.requireNonNull(type, "type"));
        return this;
    }

    /** Compiles and applies arbitrary vanilla components represented as standard Java objects via Mojang codecs. */
    public ItemFactory applyRawComponents(Map<String, Object> rawComponents) {
        return applyRawComponents(rawComponents, List.of());
    }

    /** Compiles and applies raw components and explicit component removals via Mojang codecs. */
    public ItemFactory applyRawComponents(Map<String, Object> rawComponents, List<String> removeComponents) {
        Objects.requireNonNull(rawComponents, "rawComponents");
        Objects.requireNonNull(removeComponents, "removeComponents");
        if (rawComponents.isEmpty() && removeComponents.isEmpty()) return this;
        ConfigDiagnostics diag = new ConfigDiagnostics();
        NativeItemComponents.CompiledPatch patch =
                NativeItemComponents.compilePatch(rawComponents, removeComponents, diag, null, null);
        diag.throwIfErrors("ItemFactory.applyRawComponents");
        return applyCompiledPatch(patch);
    }

    /** Exports all non-default data components (including {@code !minecraft:...} removals) as an immutable Java map. */
    public static Map<String, Object> exportComponents(ItemStack stack) {
        return NativeItemComponents.exportComponents(Objects.requireNonNull(stack, "stack"));
    }

    ItemFactory applyCompiledPatch(NativeItemComponents.CompiledPatch patch) {
        this.stack = NativeItemComponents.applyCompiledPatch(this.stack, patch);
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
        for (int i = 0, n = lines.size(); i < n; i++) normalized.add(stripDefaultItalic(lines.get(i)));
        stack.setData(DataComponentTypes.LORE, ItemLore.lore(normalized));
        return this;
    }

    public ItemFactory lore(Component... lines) { return lore(List.of(lines)); }

    public ItemFactory enchant(Enchantment enchantment, int level) {
        return enchantments(Map.of(Objects.requireNonNull(enchantment, "enchantment"), level));
    }

    /** Merges {@code enchants} into any existing {@code DataComponentTypes.ENCHANTMENTS}. */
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

    /** Configures a player head profile via Paper 26.3 {@code DataComponentTypes.PROFILE} (zero reflection). */
    public ItemFactory skullProfile(@Nullable UUID uuid, @Nullable String name, @Nullable String base64Texture) {
        return skullProfile(uuid, name, base64Texture, null);
    }

    /** Configures a signed player head profile via Paper 26.3 {@code DataComponentTypes.PROFILE} (zero reflection). */
    public ItemFactory skullProfile(
            @Nullable UUID uuid, @Nullable String name, @Nullable String base64Texture, @Nullable String signature
    ) {
        ResolvableProfile.Builder builder = ResolvableProfile.resolvableProfile();
        if (uuid != null) builder.uuid(uuid);
        if (name != null && !name.isBlank()) builder.name(name);
        if (base64Texture != null && !base64Texture.isBlank()) {
            String sig = (signature != null && !signature.isBlank()) ? signature : null;
            builder.addProperty(new ProfileProperty("textures", base64Texture, sig));
        }
        stack.setData(DataComponentTypes.PROFILE, builder.build());
        return this;
    }

    /** Writes a string tag directly to NMS {@code DataComponents.CUSTOM_DATA} avoiding PDC container copies. */
    public ItemFactory customTag(String key, String value) {
        this.stack = ItemFastOps.updateCustomData(this.stack, w -> w.putString(key, value));
        return this;
    }

    public ItemStack build() { return stack; }

    private static Component stripDefaultItalic(Component component) {
        return component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}

package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import net.kyori.adventure.key.Key;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.CustomData;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Zero-{@code ItemMeta}, zero-copy NMS {@code DataComponents.CUSTOM_DATA} tag access (avoiding
 * {@code editPersistentDataContainer}'s per-call container copy) plus classloader-safe CraftEngine 26.10
 * custom item identification.
 * <p>
 * Note: For exact item/component similarity checks, use Paper 26.3's native {@link ItemStack#isSimilar(ItemStack)}
 * and {@link ItemStack#matchesWithoutData} directly (already zero-{@code ItemMeta} in Paper 26.3).
 */
@HotPath
public final class ItemFastOps {

    private ItemFastOps() {}

    /** Reads a string from NMS {@code DataComponents.CUSTOM_DATA} with zero NBT deep-copy via read-only {@code getUnsafe()}. */
    @ZeroAlloc
    @SuppressWarnings("deprecation") // Mojang deprecates getUnsafe() only to warn against mutating the returned CompoundTag
    public static @Nullable String readCustomString(@Nullable ItemStack stack, String tagKey) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        CustomData customData = unwrapOrCopy(stack).get(DataComponents.CUSTOM_DATA);
        if (customData == null || !customData.contains(tagKey)) {
            return null;
        }
        return customData.getUnsafe().getString(tagKey).orElse(null);
    }

    /** Writes a string into NMS {@code DataComponents.CUSTOM_DATA} on a CraftItemStack with zero ItemMeta copy. */
    public static ItemStack writeCustomString(ItemStack stack, String tagKey, String value) {
        ItemStack craft = ensureCraftStack(stack);
        net.minecraft.world.item.ItemStack nms = CraftItemStack.unwrap(craft);
        CustomData.update(DataComponents.CUSTOM_DATA, nms, tag -> tag.putString(tagKey, value));
        return craft;
    }

    /** Removes a key from NMS {@code DataComponents.CUSTOM_DATA}. */
    public static ItemStack removeCustomTag(ItemStack stack, String tagKey) {
        ItemStack craft = ensureCraftStack(stack);
        net.minecraft.world.item.ItemStack nms = CraftItemStack.unwrap(craft);
        CustomData.update(DataComponents.CUSTOM_DATA, nms, tag -> tag.remove(tagKey));
        return craft;
    }

    /** Returns the CraftEngine custom item {@link Key} if CraftEngine is enabled and the item is custom. */
    public static @Nullable Key craftEngineKey(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty() || !isCraftEngineEnabled()) {
            return null;
        }
        return CraftEngineItemBridge.customItemKey(stack);
    }

    public static boolean isCraftEngineEnabled() {
        return Bukkit.getServer() != null && Bukkit.getPluginManager().isPluginEnabled("CraftEngine");
    }

    private static net.minecraft.world.item.ItemStack unwrapOrCopy(ItemStack stack) {
        return stack instanceof CraftItemStack ? CraftItemStack.unwrap(stack) : CraftItemStack.asNMSCopy(stack);
    }

    private static ItemStack ensureCraftStack(ItemStack stack) {
        return stack instanceof CraftItemStack ? stack : CraftItemStack.asBukkitMirror(CraftItemStack.asNMSCopy(stack));
    }
}

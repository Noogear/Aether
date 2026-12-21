package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import net.kyori.adventure.key.Key;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.component.CustomData;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;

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

    /** Batched zero-NMS-leak writer mutating multiple {@code DataComponents.CUSTOM_DATA} keys in a single copy. */
    public interface CustomDataWriter {
        CustomDataWriter putString(String key, String value);
        CustomDataWriter putInt(String key, int value);
        CustomDataWriter putLong(String key, long value);
        CustomDataWriter putDouble(String key, double value);
        CustomDataWriter putBoolean(String key, boolean value);
        CustomDataWriter remove(String key);
    }

    private ItemFastOps() {}

    /** Reads a string from NMS {@code DataComponents.CUSTOM_DATA} with zero NBT deep-copy via read-only {@code getUnsafe()}. */
    @ZeroAlloc
    @SuppressWarnings("deprecation")
    public static @Nullable String readCustomString(@Nullable ItemStack stack, String tagKey) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getString(tagKey).orElse(null) : null;
    }

    @ZeroAlloc
    public static int readCustomInt(@Nullable ItemStack stack, String tagKey, int defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getIntOr(tagKey, defaultValue) : defaultValue;
    }

    @ZeroAlloc
    public static long readCustomLong(@Nullable ItemStack stack, String tagKey, long defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getLongOr(tagKey, defaultValue) : defaultValue;
    }

    @ZeroAlloc
    public static double readCustomDouble(@Nullable ItemStack stack, String tagKey, double defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getDoubleOr(tagKey, defaultValue) : defaultValue;
    }

    @ZeroAlloc
    public static boolean readCustomBoolean(@Nullable ItemStack stack, String tagKey, boolean defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getBooleanOr(tagKey, defaultValue) : defaultValue;
    }

    /** Applies multiple custom-data edits in a single {@code CustomData.update} copy. */
    public static ItemStack updateCustomData(ItemStack stack, Consumer<CustomDataWriter> mutator) {
        Objects.requireNonNull(stack, "stack");
        Objects.requireNonNull(mutator, "mutator");
        ItemStack craft = ensureCraftStack(stack);
        net.minecraft.world.item.ItemStack nms = CraftItemStack.unwrap(craft);
        CustomData.update(DataComponents.CUSTOM_DATA, nms, tag -> mutator.accept(new TagWriter(tag)));
        return craft;
    }

    /** Writes a string into NMS {@code DataComponents.CUSTOM_DATA} on a CraftItemStack with zero ItemMeta copy. */
    public static ItemStack writeCustomString(ItemStack stack, String tagKey, String value) {
        return updateCustomData(stack, w -> w.putString(tagKey, value));
    }

    /** Removes a key from NMS {@code DataComponents.CUSTOM_DATA}. */
    public static ItemStack removeCustomTag(ItemStack stack, String tagKey) {
        return updateCustomData(stack, w -> w.remove(tagKey));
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

    @SuppressWarnings("deprecation") // Mojang deprecates getUnsafe() only to warn against mutating the returned CompoundTag
    private static @Nullable CompoundTag readOnlyCustomTag(@Nullable ItemStack stack, String tagKey) {
        if (stack == null || stack.isEmpty()) return null;
        CustomData customData = unwrapOrCopy(stack).get(DataComponents.CUSTOM_DATA);
        return (customData != null && customData.contains(tagKey)) ? customData.getUnsafe() : null;
    }

    private static net.minecraft.world.item.ItemStack unwrapOrCopy(ItemStack stack) {
        return stack instanceof CraftItemStack ? CraftItemStack.unwrap(stack) : CraftItemStack.asNMSCopy(stack);
    }

    private static ItemStack ensureCraftStack(ItemStack stack) {
        return stack instanceof CraftItemStack ? stack : CraftItemStack.asBukkitMirror(CraftItemStack.asNMSCopy(stack));
    }

    private record TagWriter(CompoundTag tag) implements CustomDataWriter {
        @Override public CustomDataWriter putString(String k, String v) { tag.putString(k, v); return this; }
        @Override public CustomDataWriter putInt(String k, int v) { tag.putInt(k, v); return this; }
        @Override public CustomDataWriter putLong(String k, long v) { tag.putLong(k, v); return this; }
        @Override public CustomDataWriter putDouble(String k, double v) { tag.putDouble(k, v); return this; }
        @Override public CustomDataWriter putBoolean(String k, boolean v) { tag.putBoolean(k, v); return this; }
        @Override public CustomDataWriter remove(String k) { tag.remove(k); return this; }
    }
}

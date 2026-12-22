package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.engine.internal.EngineInternals;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.component.CustomData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Direct NMS {@code DataComponents.CUSTOM_DATA} tag reader and batched writer avoiding
 * {@code editPersistentDataContainer}'s per-call container copy.
 */
@HotPath
public final class ItemCustomData {

    /** Batched writer mutating multiple {@code DataComponents.CUSTOM_DATA} keys in a single patch copy. */
    public interface Writer {
        Writer putString(String key, String value);
        Writer putInt(String key, int value);
        Writer putLong(String key, long value);
        Writer putDouble(String key, double value);
        Writer putBoolean(String key, boolean value);
        Writer remove(String key);
    }

    private ItemCustomData() {}

    /** Reads a string from NMS {@code DataComponents.CUSTOM_DATA} via read-only {@code getUnsafe()}. */
    @ZeroAlloc
    public static @Nullable String readString(@Nullable ItemStack stack, String tagKey) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getString(tagKey).orElse(null) : null;
    }

    @ZeroAlloc
    public static int readInt(@Nullable ItemStack stack, String tagKey, int defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getIntOr(tagKey, defaultValue) : defaultValue;
    }

    @ZeroAlloc
    public static long readLong(@Nullable ItemStack stack, String tagKey, long defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getLongOr(tagKey, defaultValue) : defaultValue;
    }

    @ZeroAlloc
    public static double readDouble(@Nullable ItemStack stack, String tagKey, double defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getDoubleOr(tagKey, defaultValue) : defaultValue;
    }

    @ZeroAlloc
    public static boolean readBoolean(@Nullable ItemStack stack, String tagKey, boolean defaultValue) {
        CompoundTag tag = readOnlyCustomTag(stack, tagKey);
        return tag != null ? tag.getBooleanOr(tagKey, defaultValue) : defaultValue;
    }

    /** Applies multiple custom-data edits in a single {@code CustomData.update} copy. */
    public static ItemStack update(ItemStack stack, Consumer<Writer> mutator) {
        Objects.requireNonNull(stack, "stack");
        Objects.requireNonNull(mutator, "mutator");
        ItemStack craft = EngineInternals.ensureCraftStack(stack);
        net.minecraft.world.item.ItemStack nms = CraftItemStack.unwrap(craft);
        CustomData.update(DataComponents.CUSTOM_DATA, nms, tag -> mutator.accept(new TagWriter(tag)));
        return craft;
    }

    @SuppressWarnings("deprecation") // Mojang deprecates getUnsafe() only to warn against mutating the returned CompoundTag
    private static @Nullable CompoundTag readOnlyCustomTag(@Nullable ItemStack stack, String tagKey) {
        if (stack == null || stack.isEmpty()) return null;
        CustomData customData = EngineInternals.unwrapNmsItem(stack).get(DataComponents.CUSTOM_DATA);
        return (customData != null && customData.contains(tagKey)) ? customData.getUnsafe() : null;
    }

    private record TagWriter(CompoundTag tag) implements Writer {
        @Override public Writer putString(String k, String v) { tag.putString(k, v); return this; }
        @Override public Writer putInt(String k, int v) { tag.putInt(k, v); return this; }
        @Override public Writer putLong(String k, long v) { tag.putLong(k, v); return this; }
        @Override public Writer putDouble(String k, double v) { tag.putDouble(k, v); return this; }
        @Override public Writer putBoolean(String k, boolean v) { tag.putBoolean(k, v); return this; }
        @Override public Writer remove(String k) { tag.remove(k); return this; }
    }
}

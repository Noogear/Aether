package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable, zero-{@code ItemMeta}, count-independent item identity key backed by a detached
 * MC 26.3 {@code net.minecraft.world.item.ItemStack} snapshot and Mojang's native
 * {@code ItemStack.hashItemAndComponents} / {@code isSameItemSameComponents}.
 * Suitable as a {@code Map}/{@code Set} key for virtual storage chests, EMC graphs, auctions, and filters.
 */
@HotPath
public final class ItemSignature {

    private final net.minecraft.world.item.ItemStack nmsSnapshot;
    private final int hash;
    private final Material material;
    private final @Nullable Key craftEngineKey;

    private ItemSignature(
            net.minecraft.world.item.ItemStack nmsSnapshot,
            Material material,
            @Nullable Key craftEngineKey
    ) {
        this.nmsSnapshot = nmsSnapshot;
        this.hash = net.minecraft.world.item.ItemStack.hashItemAndComponents(nmsSnapshot);
        this.material = Objects.requireNonNull(material, "material");
        this.craftEngineKey = craftEngineKey;
    }

    /** Captures an immutable count-1 signature from a non-empty Bukkit {@link ItemStack}. */
    public static ItemSignature of(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty()) {
            throw new IllegalArgumentException("Cannot create ItemSignature from empty ItemStack");
        }
        net.minecraft.world.item.ItemStack raw = stack instanceof CraftItemStack
                ? CraftItemStack.unwrap(stack)
                : CraftItemStack.asNMSCopy(stack);
        return new ItemSignature(raw.copyWithCount(1), stack.getType(), ItemFastOps.craftEngineKey(stack));
    }

    /** Restores an {@link ItemSignature} from Paper 26.3 native {@link ItemStack#serializeAsBytes()} bytes. */
    public static ItemSignature fromBytes(byte[] serialized) {
        Objects.requireNonNull(serialized, "serialized");
        if (serialized.length == 0) {
            throw new IllegalArgumentException("Serialized ItemSignature bytes cannot be empty");
        }
        return of(ItemStack.deserializeBytes(serialized));
    }

    /** Package-private headless factory for deterministic unit tests without CraftServer bootstrap. */
    static ItemSignature ofNms(
            net.minecraft.world.item.ItemStack nmsStack,
            Material material,
            @Nullable Key craftEngineKey
    ) {
        Objects.requireNonNull(nmsStack, "nmsStack");
        if (nmsStack.isEmpty()) {
            throw new IllegalArgumentException("Cannot create ItemSignature from empty NMS ItemStack");
        }
        return new ItemSignature(nmsStack.copyWithCount(1), material, craftEngineKey);
    }

    public Material material() {
        return material;
    }

    public @Nullable Key craftEngineKey() {
        return craftEngineKey;
    }

    /** Zero-allocation match check against a Bukkit {@link ItemStack} ignoring stack count. */
    @ZeroAlloc
    public boolean matches(@Nullable ItemStack candidate) {
        if (candidate == null || candidate.isEmpty() || candidate.getType() != material) {
            return false;
        }
        net.minecraft.world.item.ItemStack raw = candidate instanceof CraftItemStack
                ? CraftItemStack.unwrap(candidate)
                : CraftItemStack.asNMSCopy(candidate);
        return net.minecraft.world.item.ItemStack.isSameItemSameComponents(nmsSnapshot, raw);
    }

    boolean matchesNms(net.minecraft.world.item.ItemStack candidate) {
        if (candidate.isEmpty()) {
            return false;
        }
        return net.minecraft.world.item.ItemStack.isSameItemSameComponents(nmsSnapshot, candidate);
    }

    /** Materializes a fresh detached Bukkit {@link ItemStack} copy with count 1. */
    public ItemStack toItemStack() {
        return toItemStack(1);
    }

    /** Materializes a fresh detached Bukkit {@link ItemStack} copy with the requested stack count. */
    public ItemStack toItemStack(int amount) {
        int clamped = Math.max(1, amount);
        return CraftItemStack.asBukkitCopy(nmsSnapshot.copyWithCount(clamped));
    }

    /** Serializes this signature using Paper 26.3's native binary {@link ItemStack#serializeAsBytes()} codec. */
    public byte[] toBytes() {
        return toItemStack(1).serializeAsBytes();
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof ItemSignature other)) {
            return false;
        }
        return this.hash == other.hash
                && this.material == other.material
                && net.minecraft.world.item.ItemStack.isSameItemSameComponents(this.nmsSnapshot, other.nmsSnapshot);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        return craftEngineKey != null
                ? "ItemSignature[" + material + ", ce=" + craftEngineKey.asString() + "]"
                : "ItemSignature[" + material + "]";
    }
}

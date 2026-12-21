package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.runtime.AetherServiceHub;
import org.bukkit.Material;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable, zero-{@code ItemMeta}, count-independent item identity key backed by a detached
 * MC 26.3 {@code net.minecraft.world.item.ItemStack} snapshot, Mojang's native
 * {@code hashItemAndComponents}/{@code isSameItemSameComponents}, and optional {@link ItemRegistry}
 * canonical custom item ID (e.g. {@code "craftengine:aether:relic"}, {@code "pets:fire_dragon"}).
 */
@HotPath
public final class ItemSignature {

    private final net.minecraft.world.item.ItemStack nmsSnapshot;
    private final int hash;
    private final Material material;
    private final @Nullable String customItemId;

    private ItemSignature(
            net.minecraft.world.item.ItemStack nmsSnapshot,
            Material material,
            @Nullable String customItemId
    ) {
        this.nmsSnapshot = nmsSnapshot;
        this.hash = net.minecraft.world.item.ItemStack.hashItemAndComponents(nmsSnapshot);
        this.material = Objects.requireNonNull(material, "material");
        this.customItemId = customItemId;
    }

    /** Captures an immutable count-1 signature using the hosted {@link ItemRegistry} if installed. */
    public static ItemSignature of(ItemStack stack) {
        return of(stack, AetherServiceHub.find(ItemRegistry.class));
    }

    /** Captures an immutable count-1 signature resolving {@link #customItemId()} through {@code registry}. */
    public static ItemSignature of(ItemStack stack, @Nullable ItemRegistry registry) {
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty()) throw new IllegalArgumentException("Cannot create ItemSignature from empty ItemStack");
        String customId = registry != null ? registry.identify(stack) : null;
        return new ItemSignature(EngineInternals.unwrapNmsItem(stack).copyWithCount(1), stack.getType(), customId);
    }

    /** Restores an {@link ItemSignature} from Paper 26.3 native {@link ItemStack#serializeAsBytes()} bytes. */
    public static ItemSignature fromBytes(byte[] serialized) {
        Objects.requireNonNull(serialized, "serialized");
        if (serialized.length == 0) throw new IllegalArgumentException("Serialized ItemSignature bytes cannot be empty");
        return of(ItemStack.deserializeBytes(serialized));
    }

    /** Package-private headless factory for deterministic unit tests without CraftServer bootstrap. */
    static ItemSignature ofNms(
            net.minecraft.world.item.ItemStack nmsStack, Material material, @Nullable String customItemId
    ) {
        Objects.requireNonNull(nmsStack, "nmsStack");
        if (nmsStack.isEmpty()) throw new IllegalArgumentException("Cannot create ItemSignature from empty NMS ItemStack");
        return new ItemSignature(nmsStack.copyWithCount(1), material, customItemId);
    }

    public Material material() { return material; }
    public @Nullable String customItemId() { return customItemId; }

    /** Zero-allocation match check against a Bukkit {@link ItemStack} ignoring stack count. */
    @ZeroAlloc
    public boolean matches(@Nullable ItemStack candidate) {
        if (candidate == null || candidate.isEmpty() || candidate.getType() != material) return false;
        return net.minecraft.world.item.ItemStack.isSameItemSameComponents(nmsSnapshot, EngineInternals.unwrapNmsItem(candidate));
    }

    boolean matchesNms(net.minecraft.world.item.ItemStack candidate) {
        return !candidate.isEmpty() && net.minecraft.world.item.ItemStack.isSameItemSameComponents(nmsSnapshot, candidate);
    }

    /** Materializes a fresh detached Bukkit {@link ItemStack} copy with the requested stack count. */
    public ItemStack toItemStack(int amount) {
        return CraftItemStack.asBukkitCopy(nmsSnapshot.copyWithCount(Math.max(1, amount)));
    }

    /** Serializes this signature using Paper 26.3's native binary {@link ItemStack#serializeAsBytes()} codec. */
    public byte[] toBytes() { return toItemStack(1).serializeAsBytes(); }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof ItemSignature other)) return false;
        return this.hash == other.hash
                && this.material == other.material
                && net.minecraft.world.item.ItemStack.isSameItemSameComponents(this.nmsSnapshot, other.nmsSnapshot);
    }

    @Override
    public int hashCode() { return hash; }

    @Override
    public String toString() {
        return customItemId != null
                ? "ItemSignature[" + material + ", custom=" + customItemId + "]"
                : "ItemSignature[" + material + "]";
    }
}

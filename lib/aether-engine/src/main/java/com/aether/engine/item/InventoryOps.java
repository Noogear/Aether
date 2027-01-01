package com.aether.engine.item;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.internal.EngineInternals;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Slot-indexed inventory operations built on DataComponents, avoiding full {@code getContents()} array copies.
 * Automatically scopes {@link PlayerInventory} operations to storage slots {@code 0..35} so armor and
 * offhand slots are never overwritten or stripped.
 */
@HotPath
@RegionThreadOnly
public final class InventoryOps {

    private static final int PLAYER_STORAGE_SLOTS = 36;

    /** Receives raw world and block coordinates for container positions without allocating {@link Location}. */
    @FunctionalInterface
    public interface BlockPosConsumer {
        void accept(World world, int blockX, int blockZ);
    }

    /** Physical block backing is reported separately from mobile and virtual inventories. */
    public enum ContainerKind { BLOCK, ENTITY, VIRTUAL_OR_UNKNOWN }

    /** Receives exact coordinates, including both halves of a compound inventory. */
    @FunctionalInterface
    public interface BlockPos3DConsumer {
        void accept(World world, int x, int y, int z);
    }

    /** Actual partner of a newly placed double chest, without creating a Bukkit block data wrapper. */
    public static @Nullable BlockFace chestPartner(Block block) {
        return partnerFace(((CraftBlock) block).getBlockState());
    }

    static @Nullable BlockFace partnerFace(BlockState state) {
        if (!(state.getBlock() instanceof ChestBlock) || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return null;
        return CraftBlock.notchToBlockFace(ChestBlock.getConnectedDirection(state));
    }

    public static ContainerKind forEachBlockPosition(Inventory inventory, BlockPos3DConsumer consumer) {
        return inventory instanceof CraftInventory craft ? visitBlocks(craft.getInventory(), consumer)
                : ContainerKind.VIRTUAL_OR_UNKNOWN;
    }

    private static ContainerKind visitBlocks(Container container, BlockPos3DConsumer consumer) {
        if (container instanceof BlockEntity block && block.getLevel() != null) {
            var pos = block.getBlockPos();
            consumer.accept(block.getLevel().getWorld(), pos.getX(), pos.getY(), pos.getZ());
            return ContainerKind.BLOCK;
        }
        if (container instanceof CompoundContainer pair) {
            var first = visitBlocks(pair.container1, consumer);
            var second = visitBlocks(pair.container2, consumer);
            return first == second ? first : ContainerKind.VIRTUAL_OR_UNKNOWN;
        }
        if (container instanceof ContainerStock stock) return visitBlocks(stock.origin(), consumer);
        return container instanceof net.minecraft.world.entity.Entity ? ContainerKind.ENTITY : ContainerKind.VIRTUAL_OR_UNKNOWN;
    }

    private InventoryOps() {}

    /** Returns {@code true} when both inventories are single block/entity containers inside the same world chunk. */
    public static boolean isSameChunk(Inventory source, Inventory destination) {
        if (source == destination) return true;
        if (!(source instanceof CraftInventory srcCraft) || !(destination instanceof CraftInventory dstCraft)) return false;
        Container s = srcCraft.getInventory(), d = dstCraft.getInventory();
        Object sw = singleWorld(s);
        if (sw == null || sw != singleWorld(d)) return false;
        return (singleBlockX(s) >> 4) == (singleBlockX(d) >> 4)
                && (singleBlockZ(s) >> 4) == (singleBlockZ(d) >> 4);
    }

    /** Visits every backing block/entity coordinate (including both halves of a double chest) without {@link Location}. */
    public static boolean forEachPosition(Inventory inventory, BlockPosConsumer consumer) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(consumer, "consumer");
        if (inventory instanceof CraftInventory craft) {
            return visitNativeContainer(craft.getInventory(), consumer);
        }
        Location loc = inventory.getLocation();
        if (loc == null || loc.getWorld() == null) return false;
        consumer.accept(loc.getWorld(), loc.getBlockX(), loc.getBlockZ());
        return true;
    }

    private static boolean visitNativeContainer(Container container, BlockPosConsumer consumer) {
        if (container instanceof BlockEntity be) {
            if (be.getLevel() == null) return false;
            consumer.accept(be.getLevel().getWorld(), be.getBlockPos().getX(), be.getBlockPos().getZ());
            return true;
        }
        if (container instanceof CompoundContainer cc) {
            boolean first = visitNativeContainer(cc.container1, consumer);
            boolean second = visitNativeContainer(cc.container2, consumer);
            return first || second;
        }
        if (container instanceof net.minecraft.world.entity.Entity e) {
            consumer.accept(e.level().getWorld(), e.getBlockX(), e.getBlockZ());
            return true;
        }
        Location fallback = container.getLocation();
        if (fallback == null || fallback.getWorld() == null) return false;
        consumer.accept(fallback.getWorld(), fallback.getBlockX(), fallback.getBlockZ());
        return true;
    }

    private static @Nullable Object singleWorld(Container c) {
        if (c instanceof BlockEntity be) return be.getLevel();
        if (c instanceof net.minecraft.world.entity.Entity e) return e.level();
        return null;
    }

    private static int singleBlockX(Container c) {
        return c instanceof BlockEntity be ? be.getBlockPos().getX() : ((net.minecraft.world.entity.Entity) c).getBlockX();
    }

    private static int singleBlockZ(Container c) {
        return c instanceof BlockEntity be ? be.getBlockPos().getZ() : ((net.minecraft.world.entity.Entity) c).getBlockZ();
    }

    /** Counts total items in storage slots satisfying {@code matcher}. */
    public static int countMatching(Inventory inventory, ItemMatcher matcher) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(matcher, "matcher");
        int limit = storageLimit(inventory);
        int total = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot != null && !slot.isEmpty() && matcher.matches(slot)) {
                total += slot.getAmount();
            }
        }
        return total;
    }

    /** Counts total items in storage slots similar to {@code template} with zero CraftItemStack wrapper allocation on NMS containers. */
    public static int countSimilar(Inventory inventory, ItemStack template) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(template, "template");
        if (template.isEmpty()) return 0;
        int limit = storageLimit(inventory);
        if (inventory instanceof CraftInventory craftInv) {
            return countSimilarNative(craftInv.getInventory(), EngineInternals.unwrapNmsItem(template), limit);
        }
        int total = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot != null && !slot.isEmpty() && slot.isSimilar(template)) total += slot.getAmount();
        }
        return total;
    }

    // 可信库存绕过自动化方向限制，仍遵循原版容器的物品类型限制。
    static boolean accepts(Inventory inventory, ItemStack template) {
        if (!(inventory instanceof CraftInventory craft)) return true;
        var source = craft.getInventory();
        if (source instanceof ContainerStock stock) return stock.canPlaceItem(0, EngineInternals.unwrapNmsItem(template));
        if (source instanceof net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity box) {
            return box.canPlaceItemThroughFace(0, EngineInternals.unwrapNmsItem(template), net.minecraft.core.Direction.UP);
        }
        return true;
    }

    /** Computes maximum additional quantity of {@code template} that fits without mutating or wrapping NMS slots. */
    public static int availableSpace(Inventory inventory, ItemStack template) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(template, "template");
        if (template.isEmpty() || !accepts(inventory, template)) return 0;
        int stackCap = effectiveStackCap(inventory, template);
        int limit = storageLimit(inventory);
        if (inventory instanceof CraftInventory craftInv) {
            return availableSpaceNative(craftInv.getInventory(), EngineInternals.unwrapNmsItem(template), stackCap, limit);
        }
        int space = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot == null || slot.isEmpty()) space += stackCap;
            else if (slot.isSimilar(template) && slot.getAmount() < stackCap) space += stackCap - slot.getAmount();
        }
        return space;
    }

    private static int countSimilarNative(Container container, net.minecraft.world.item.ItemStack nmsTemplate, int limit) {
        int total = 0;
        int bound = Math.min(limit, container.getContainerSize());
        for (int i = 0; i < bound; i++) {
            net.minecraft.world.item.ItemStack slot = container.getItem(i);
            if (!slot.isEmpty() && net.minecraft.world.item.ItemStack.isSameItemSameComponents(slot, nmsTemplate)) {
                total += slot.getCount();
            }
        }
        return total;
    }

    private static int availableSpaceNative(
            Container container, net.minecraft.world.item.ItemStack nmsTemplate, int stackCap, int limit
    ) {
        int space = 0;
        int bound = Math.min(limit, container.getContainerSize());
        for (int i = 0; i < bound; i++) {
            net.minecraft.world.item.ItemStack slot = container.getItem(i);
            if (slot.isEmpty()) space += stackCap;
            else if (slot.getCount() < stackCap && net.minecraft.world.item.ItemStack.isSameItemSameComponents(slot, nmsTemplate)) {
                space += stackCap - slot.getCount();
            }
        }
        return space;
    }

    /**
     * Inserts up to {@code amount} copies of {@code template}, merging into existing partial stacks first
     * and then filling empty storage slots. Returns the remaining uninserted count.
     */
    public static int insertAmount(Inventory inventory, ItemStack template, int amount) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(template, "template");
        if (amount < 0) throw new IllegalArgumentException("amount must be >= 0: " + amount);
        if (template.isEmpty() || amount == 0 || !accepts(inventory, template)) {
            return amount;
        }
        int stackCap = effectiveStackCap(inventory, template);
        int limit = storageLimit(inventory);
        int remaining = mergeIntoExisting(inventory, template, amount, stackCap, limit);
        if (remaining > 0) {
            remaining = fillEmptySlots(inventory, template, remaining, stackCap, limit);
        }
        return remaining;
    }

    /**
     * Inserts up to {@code amount} copies of {@code template} into the player's storage slots, dropping any
     * overflow cleanly at the player's location in max-stack chunks. Returns the number of dropped items.
     */
    public static int insertOrDrop(Player player, ItemStack template, int amount) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(template, "template");
        if (amount < 0) throw new IllegalArgumentException("amount must be >= 0: " + amount);
        if (player instanceof CraftPlayer craft) {
            TickThread.ensureTickThread(craft.getHandle(), "InventoryOps#insertOrDrop must run on player entity thread");
        }
        if (template.isEmpty() || amount == 0) return 0;
        int remaining = insertAmount(player.getInventory(), template, amount);
        if (remaining <= 0) {
            return 0;
        }
        World world = player.getWorld();
        Location dropLoc = player.getLocation();
        int stackCap = Math.max(1, template.getMaxStackSize());
        int dropped = remaining;
        while (remaining > 0) {
            int chunk = Math.min(stackCap, remaining);
            ItemStack drop = template.clone();
            drop.setAmount(chunk);
            world.dropItemNaturally(dropLoc, drop);
            remaining -= chunk;
        }
        return dropped;
    }

    /**
     * Extracts up to {@code maxAmount} matching items from storage slots, optionally emitting each removed
     * stack slice to {@code extractedSink}. Returns the total number of items removed.
     */
    public static int extract(
            Inventory inventory,
            ItemMatcher matcher,
            int maxAmount,
            @Nullable Consumer<ItemStack> extractedSink
    ) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(matcher, "matcher");
        if (maxAmount < 0) throw new IllegalArgumentException("maxAmount must be >= 0: " + maxAmount);
        if (maxAmount == 0) {
            return 0;
        }
        int limit = storageLimit(inventory);
        int needed = maxAmount;
        for (int i = 0; i < limit && needed > 0; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot == null || !matcher.matches(slot)) {
                continue;
            }
            int take = Math.min(slot.getAmount(), needed);
            emitSlice(slot, take, extractedSink);
            if (take == slot.getAmount()) {
                inventory.setItem(i, null);
            } else {
                slot.setAmount(slot.getAmount() - take);
                inventory.setItem(i, slot);
            }
            needed -= take;
        }
        return maxAmount - needed;
    }

    /** Atomically removes {@code exactAmount} matching items only if enough items are present. */
    public static boolean removeExact(Inventory inventory, ItemMatcher matcher, int exactAmount) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(matcher, "matcher");
        if (exactAmount < 0) throw new IllegalArgumentException("exactAmount must be >= 0: " + exactAmount);
        if (exactAmount == 0) {
            return true;
        }
        if (countMatching(inventory, matcher) < exactAmount) {
            return false;
        }
        return extract(inventory, matcher, exactAmount, null) == exactAmount;
    }

    /**
     * Lossless cross-inventory transfer of up to {@code maxAmount} items matching {@code matcher}
     * from {@code source} into {@code target}. Re-inserts any unexpected remainder back into
     * {@code source} so items can never vanish during transfer.
     */
    public static int transfer(Inventory source, Inventory target, ItemMatcher matcher, int maxAmount) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(matcher, "matcher");
        if (maxAmount < 0) throw new IllegalArgumentException("maxAmount must be >= 0: " + maxAmount);
        if (source == target || maxAmount == 0) return 0;
        int limit = storageLimit(source);
        int remaining = maxAmount;
        for (int i = 0; i < limit && remaining > 0; i++) {
            ItemStack slot = source.getItem(i);
            if (slot == null || slot.isEmpty() || !matcher.matches(slot)) continue;
            int fit = availableSpace(target, slot);
            if (fit <= 0) continue;
            int move = Math.min(Math.min(slot.getAmount(), remaining), fit);
            int uninserted = insertAmount(target, slot, move);
            int moved = move - uninserted;
            if (moved <= 0) continue;
            if (moved == slot.getAmount()) {
                source.setItem(i, null);
            } else {
                slot.setAmount(slot.getAmount() - moved);
                source.setItem(i, slot);
            }
            remaining -= moved;
        }
        return maxAmount - remaining;
    }

    private static int mergeIntoExisting(
            Inventory inventory,
            ItemStack template,
            int remaining,
            int stackCap,
            int limit
    ) {
        for (int i = 0; i < limit && remaining > 0; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot == null || slot.isEmpty() || !slot.isSimilar(template)) {
                continue;
            }
            int room = stackCap - slot.getAmount();
            if (room <= 0) {
                continue;
            }
            int add = Math.min(room, remaining);
            slot.setAmount(slot.getAmount() + add);
            inventory.setItem(i, slot);
            remaining -= add;
        }
        return remaining;
    }

    private static int fillEmptySlots(
            Inventory inventory,
            ItemStack template,
            int remaining,
            int stackCap,
            int limit
    ) {
        for (int i = 0; i < limit && remaining > 0; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot != null && !slot.isEmpty()) {
                continue;
            }
            int add = Math.min(stackCap, remaining);
            ItemStack copy = template.clone();
            copy.setAmount(add);
            inventory.setItem(i, copy);
            remaining -= add;
        }
        return remaining;
    }

    private static void emitSlice(ItemStack slot, int take, @Nullable Consumer<ItemStack> sink) {
        if (sink == null) {
            return;
        }
        ItemStack slice = slot.clone();
        slice.setAmount(take);
        sink.accept(slice);
    }

    static int storageLimit(Inventory inventory) {
        return inventory instanceof PlayerInventory
                ? Math.min(PLAYER_STORAGE_SLOTS, inventory.getSize())
                : inventory.getSize();
    }

    static int effectiveStackCap(Inventory inventory, ItemStack template) {
        return Math.max(1, Math.min(template.getMaxStackSize(), inventory.getMaxStackSize()));
    }
}

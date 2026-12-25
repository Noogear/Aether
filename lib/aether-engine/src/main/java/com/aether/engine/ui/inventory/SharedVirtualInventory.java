package com.aether.engine.ui.inventory;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.item.ItemMatcher;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Folia-safe, multi-viewer transactional virtual inventory decoupled from any specific UI layer
 * via {@link VirtualInventoryViewer}. Supports atomic slot interactions ({@link #applySlotClick}),
 * CAS updates ({@link #replaceIfUnchanged}), anti-dupe viewer freeze ({@link #invalidateAndFreeze}),
 * suction deposits, and native Paper binary persistence with zero network IO inside locks ({@code CONC-04}).
 */
@ThreadSafe
public final class SharedVirtualInventory {

    /** Supported atomic click operations against a single virtual slot. */
    public enum SlotClickKind { LEFT, RIGHT, DROP_ONE, DROP_ALL }

    /** Immutable outcome of an atomic {@link #applySlotClick} operation. */
    public record SlotClickResult(boolean changed, org.bukkit.inventory.@Nullable ItemStack newSlotItem,
                                  org.bukkit.inventory.@Nullable ItemStack newCarried, org.bukkit.inventory.@Nullable ItemStack droppedItem) {}

    private final ReentrantLock lock = new ReentrantLock();
    private final ItemStack[] slots;
    private final int maxStackSize;
    private final @Nullable Predicate<org.bukkit.inventory.ItemStack> filter;
    private final Set<VirtualInventoryViewer> viewers = ConcurrentHashMap.newKeySet();
    private final AtomicLong revision = new AtomicLong();
    private volatile boolean frozen;
    private volatile @Nullable Consumer<SharedVirtualInventory> changeListener;

    public static final int MAX_SIZE = 4_096;

    public SharedVirtualInventory(int size, int maxStackSize, @Nullable Predicate<org.bukkit.inventory.ItemStack> filter) {
        if (size < 1 || size > MAX_SIZE) throw new IllegalArgumentException("SharedVirtualInventory size must be 1.." + MAX_SIZE + ": " + size);
        this.slots = new ItemStack[size];
        Arrays.fill(this.slots, ItemStack.EMPTY);
        if (maxStackSize < 1 || maxStackSize > 99) {
            throw new IllegalArgumentException("maxStackSize must be in [1, 99]: " + maxStackSize);
        }
        this.maxStackSize = maxStackSize;
        this.filter = filter;
    }

    public int size() { return slots.length; }
    public int maxStackSize() { return maxStackSize; }
    public long revision() { return revision.get(); }
    public int viewerCount() { return viewers.size(); }
    public boolean isFrozen() { return frozen; }
    public SharedVirtualInventory onChange(@Nullable Consumer<SharedVirtualInventory> listener) {
        this.changeListener = listener;
        return this;
    }

    /** Registers a viewer observer; closing the returned registration detaches it cleanly. */
    public Registration addViewer(VirtualInventoryViewer viewer) {
        Objects.requireNonNull(viewer, "viewer");
        boolean notifyFrozen = false;
        lock.lock();
        try {
            if (frozen) notifyFrozen = true;
            else viewers.add(viewer);
        } finally {
            lock.unlock();
        }
        if (notifyFrozen) viewer.onInventoryFrozen();
        return () -> viewers.remove(viewer);
    }

    /** Returns a detached Bukkit snapshot of slots {@code [offset, offset + length)}. */
    public org.bukkit.inventory.@Nullable ItemStack[] snapshotSlice(int offset, int length) {
        checkSlice(offset, length);
        org.bukkit.inventory.@Nullable ItemStack[] copy = new org.bukkit.inventory.ItemStack[length];
        lock.lock();
        try {
            for (int i = 0; i < length; i++) copy[i] = EngineInternals.toBukkitCopyOrNull(slots[offset + i]);
        } finally { lock.unlock(); }
        return copy;
    }

    public org.bukkit.inventory.@Nullable ItemStack getItem(int slot) {
        checkSlot(slot);
        lock.lock();
        try {
            return EngineInternals.toBukkitCopyOrNull(slots[slot]);
        } finally {
            lock.unlock();
        }
    }

    public void setItem(int slot, org.bukkit.inventory.@Nullable ItemStack item) {
        checkSlot(slot);
        ItemStack nms = EngineInternals.toNmsCopy(item);
        long rev;
        lock.lock();
        try {
            if (frozen) return;
            slots[slot] = nms;
            rev = revision.incrementAndGet();
        } finally {
            lock.unlock();
        }
        notifySlotChanged(slot, nms, rev, null);
        fireChangeListener();
    }

    /** Atomic CAS slot update (e.g. tool durability tick without clobbering concurrent swaps). */
    public boolean replaceIfUnchanged(int slot, org.bukkit.inventory.@Nullable ItemStack expected, org.bukkit.inventory.@Nullable ItemStack replacement) {
        checkSlot(slot);
        ItemStack repNms = EngineInternals.toNmsCopy(replacement);
        long rev = replaceLocked(slot, EngineInternals.toNmsCopy(expected), repNms);
        if (rev < 0L) return false;
        notifySlotChanged(slot, repNms, rev, null);
        fireChangeListener();
        return true;
    }

    /** Executes an atomic viewer slot interaction under lock and broadcasts diffs to sibling viewers. */
    public SlotClickResult applySlotClick(
            int slot, org.bukkit.inventory.@Nullable ItemStack carried, SlotClickKind kind, @Nullable VirtualInventoryViewer excludeViewer
    ) {
        checkSlot(slot);
        Objects.requireNonNull(kind, "kind");
        SharedInventoryClickOps.ClickDelta delta;
        long rev = 0L;
        lock.lock();
        try {
            if (frozen) return new SlotClickResult(false, EngineInternals.toBukkitCopyOrNull(slots[slot]), carried, null);
            delta = SharedInventoryClickOps.applyClick(slots, slot, EngineInternals.toNmsCopy(carried), kind, maxStackSize, filter);
            if (delta.changed()) rev = revision.incrementAndGet();
        } finally { lock.unlock(); }
        if (delta.changed()) {
            notifySlotChanged(slot, delta.newSlotItem(), rev, excludeViewer);
            fireChangeListener();
        }
        return new SlotClickResult(delta.changed(), EngineInternals.toBukkitCopyOrNull(delta.newSlotItem()),
                EngineInternals.toBukkitCopyOrNull(delta.newCarried()),
                delta.droppedItem() != null ? EngineInternals.toBukkitCopyOrNull(delta.droppedItem()) : null);
    }

    /** Atomically removes and returns the full stack in {@code slot} (for shift-click withdrawal). */
    public org.bukkit.inventory.@Nullable ItemStack takeSlot(int slot, @Nullable VirtualInventoryViewer excludeViewer) {
        checkSlot(slot);
        ItemStack taken;
        long rev;
        lock.lock();
        try {
            if (frozen || slots[slot].isEmpty()) return null;
            taken = slots[slot];
            slots[slot] = ItemStack.EMPTY;
            rev = revision.incrementAndGet();
        } finally { lock.unlock(); }
        notifySlotChanged(slot, ItemStack.EMPTY, rev, excludeViewer);
        fireChangeListener();
        return EngineInternals.toBukkitCopyOrNull(taken);
    }

    /** Atomically freezes this inventory and notifies every attached viewer (anti-dupe teardown). */
    public void invalidateAndFreeze() {
        List<VirtualInventoryViewer> toNotify;
        lock.lock();
        try {
            if (frozen) return;
            frozen = true;
            revision.incrementAndGet();
            toNotify = new ArrayList<>(viewers);
            viewers.clear();
        } finally { lock.unlock(); }
        for (int i = 0, n = toNotify.size(); i < n; i++) toNotify.get(i).onInventoryFrozen();
    }

    /** Inserts up to {@code amount} copies across all slots, returning remaining uninserted count. */
    public int insertAmount(org.bukkit.inventory.ItemStack template, int amount) {
        return insertAmountIntoSlice(0, slots.length, template, amount, null);
    }

    /** Inserts into a bounded virtual slice {@code [offset, offset + length)} so paged views never spill across pages. */
    public int insertAmountIntoSlice(
            int offset, int length, org.bukkit.inventory.ItemStack template, int amount, @Nullable VirtualInventoryViewer exclude
    ) {
        Objects.requireNonNull(template, "template");
        checkSlice(offset, length);
        if (amount < 0) throw new IllegalArgumentException("amount must be >= 0: " + amount);
        if (frozen || template.isEmpty() || amount == 0 || length == 0) return amount;
        if (filter != null && !filter.test(template)) return amount;
        return insertNmsInternal(offset, offset + length, EngineInternals.toNmsCopy(template), amount, exclude);
    }

    public int extract(ItemMatcher matcher, int maxAmount, @Nullable Consumer<org.bukkit.inventory.ItemStack> sink) {
        Objects.requireNonNull(matcher, "matcher");
        if (maxAmount < 0) throw new IllegalArgumentException("maxAmount must be >= 0: " + maxAmount);
        if (frozen || maxAmount == 0) return 0;
        List<org.bukkit.inventory.ItemStack> extracted = sink == null ? null : new ArrayList<>(4);
        IntArrayList dirtyIdx = new IntArrayList(4);
        List<ItemStack> dirtyVal = new ArrayList<>(4);
        int taken;
        long rev = 0L;
        lock.lock();
        try {
            if (frozen) return 0;
            taken = SharedInventoryClickOps.extractMatching(slots, matcher, maxAmount, extracted, dirtyIdx, dirtyVal);
            if (taken > 0) rev = revision.incrementAndGet();
        } finally { lock.unlock(); }
        if (extracted != null) {
            Consumer<org.bukkit.inventory.ItemStack> target = Objects.requireNonNull(sink);
            for (int i = 0, n = extracted.size(); i < n; i++) {
                target.accept(extracted.get(i));
            }
        }
        broadcastDirtyList(dirtyIdx, dirtyVal, rev, null);
        if (taken > 0) fireChangeListener();
        return taken;
    }

    public int countMatching(ItemMatcher matcher) {
        Objects.requireNonNull(matcher, "matcher");
        lock.lock();
        try {
            int total = 0;
            for (ItemStack slot : slots) {
                if (!slot.isEmpty() && matcher.matches(CraftItemStack.asBukkitMirror(slot))) total += slot.getCount();
            }
            return total;
        } finally { lock.unlock(); }
    }

    public byte[] serializeAsBytes() { return org.bukkit.inventory.ItemStack.serializeItemsAsBytes(snapshotSlice(0, slots.length)); }

    public void loadFromBytes(byte[] bytes) {
        org.bukkit.inventory.ItemStack[] loaded = org.bukkit.inventory.ItemStack.deserializeItemsFromBytes(Objects.requireNonNull(bytes, "bytes"));
        org.bukkit.inventory.@Nullable ItemStack[] snapshot = new org.bukkit.inventory.ItemStack[slots.length];
        long rev;
        lock.lock();
        try {
            if (frozen) return;
            for (int i = 0; i < slots.length; i++) {
                slots[i] = EngineInternals.toNmsCopy(i < loaded.length ? loaded[i] : null);
                snapshot[i] = EngineInternals.toBukkitCopyOrNull(slots[i]);
            }
            rev = revision.incrementAndGet();
        } finally { lock.unlock(); }
        notifyReloaded(snapshot, rev);
        fireChangeListener();
    }

    int insertNmsForTest(ItemStack nmsTemplate, int amount) { return insertNmsInternal(0, slots.length, nmsTemplate, amount, null); }
    int insertNmsSliceForTest(int offset, int length, ItemStack nmsTemplate, int amount) {
        checkSlice(offset, length);
        return insertNmsInternal(offset, offset + length, nmsTemplate, amount, null);
    }

    boolean replaceNmsForTest(int slot, ItemStack expected, ItemStack replacement) {
        return replaceLocked(slot, expected, replacement.copy()) >= 0L;
    }

    ItemStack getNmsForTest(int slot) {
        lock.lock();
        try {
            return slots[slot].copy();
        } finally {
            lock.unlock();
        }
    }

    private long replaceLocked(int slot, ItemStack expected, ItemStack replacement) {
        lock.lock();
        try {
            if (frozen || !SharedInventoryClickOps.exactMatch(slots[slot], expected)) return -1L;
            slots[slot] = replacement;
            return revision.incrementAndGet();
        } finally { lock.unlock(); }
    }

    private int insertNmsInternal(int from, int to, ItemStack template, int amount, @Nullable VirtualInventoryViewer exclude) {
        int cap = SharedInventoryClickOps.effectiveCap(template, maxStackSize);
        IntArrayList dirtyIndices = new IntArrayList(4);
        List<ItemStack> dirtyValues = new ArrayList<>(4);
        int remaining;
        long rev = 0L;
        lock.lock();
        try {
            if (frozen) return amount;
            remaining = SharedInventoryClickOps.mergePartial(slots, from, to, template, amount, cap, dirtyIndices, dirtyValues);
            remaining = SharedInventoryClickOps.fillEmpty(slots, from, to, template, remaining, cap, dirtyIndices, dirtyValues);
            if (!dirtyIndices.isEmpty()) rev = revision.incrementAndGet();
        } finally { lock.unlock(); }
        broadcastDirtyList(dirtyIndices, dirtyValues, rev, exclude);
        if (!dirtyIndices.isEmpty()) fireChangeListener();
        return remaining;
    }

    private void broadcastDirtyList(IntArrayList indices, List<ItemStack> values, long rev, @Nullable VirtualInventoryViewer exclude) {
        for (int i = 0, n = indices.size(); i < n; i++) notifySlotChanged(indices.getInt(i), values.get(i), rev, exclude);
    }

    private void notifySlotChanged(int virtualSlot, ItemStack nmsCopy, long rev, @Nullable VirtualInventoryViewer exclude) {
        if (viewers.isEmpty()) return;
        for (VirtualInventoryViewer viewer : viewers) {
            if (viewer == exclude) continue;
            if (!viewer.isActive()) {
                viewers.remove(viewer);
                continue;
            }
            viewer.onSlotChanged(virtualSlot, EngineInternals.toBukkitCopyOrNull(nmsCopy), rev);
        }
    }

    private void notifyReloaded(org.bukkit.inventory.@Nullable ItemStack[] fullSnapshot, long rev) {
        if (viewers.isEmpty()) return;
        for (VirtualInventoryViewer viewer : viewers) {
            if (!viewer.isActive()) {
                viewers.remove(viewer);
                continue;
            }
            viewer.onSlotsReloaded(fullSnapshot, rev);
        }
    }

    private void fireChangeListener() {
        Consumer<SharedVirtualInventory> l = this.changeListener;
        if (l != null) l.accept(this);
    }
    private void checkSlot(int slot) { if (slot < 0 || slot >= slots.length) throw new IndexOutOfBoundsException("Slot " + slot + " out of bounds for size " + slots.length); }
    private void checkSlice(int offset, int length) {
        if (offset < 0 || length < 0 || offset + length > slots.length) throw new IndexOutOfBoundsException("Slice [" + offset + ", +" + length + ") out of bounds for " + slots.length);
    }
}

package com.aether.sky.addon.oneblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.OneBlockContainerVault.ContainerHandle;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Pure primitive-{@code int[]} container slot placement engine supporting random scatter,
 * automatic horizontal/vertical center-symmetric placement, {@link MenuLayout} ASCII pattern
 * grids, and sequential/explicit slot layouts.
 */
@ThreadSafe
final class OneBlockContainerLayout {

    private static final int[] EMPTY_SLOTS = new int[0];

    enum LayoutMode { RANDOM, CENTERED, PATTERN, SEQUENTIAL }

    enum CenterSpacing { SPREAD, COMPACT }

    /** Fixed reward item with optional explicit slot ({@code -1} delegates placement to the layout mode). */
    record FixedItem(int slot, ItemSpec item) {
        FixedItem {
            Objects.requireNonNull(item, "item");
            if (slot < -1) throw new IllegalArgumentException("Invalid fixed slot: " + slot);
        }
    }

    /** Symbol binding inside a {@link LayoutMode#PATTERN} grid. */
    sealed interface PatternBinding permits FixedBinding, LootBinding {}

    record FixedBinding(ItemSpec item) implements PatternBinding {
        FixedBinding { Objects.requireNonNull(item, "item"); }
    }

    record LootBinding() implements PatternBinding {
        static final LootBinding INSTANCE = new LootBinding();
    }

    record PatternSpec(MenuLayout layout, Map<Character, PatternBinding> bindings) {
        PatternSpec {
            Objects.requireNonNull(layout, "layout");
            bindings = Map.copyOf(Objects.requireNonNull(bindings, "bindings"));
        }
    }

    private OneBlockContainerLayout() {}

    /** Populates {@code inv} deterministically according to {@code spec}'s layout mode and reward sources. */
    static void populate(
            ContainerHandle inv,
            ContainerSpec spec,
            long baseSeed,
            @Nullable Player viewer,
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder
    ) {
        if (spec.layout() == LayoutMode.PATTERN && spec.pattern() != null) {
            populatePattern(inv, spec, baseSeed, viewer, itemBuilder);
            return;
        }
        int slotCount = inv.size();
        List<ItemStack> autoItems = new ArrayList<>(spec.fixed().size() + spec.rolls());
        for (FixedItem fixed : spec.fixed()) {
            ItemStack built = itemBuilder.apply(fixed.item(), viewer);
            if (built.isEmpty()) continue;
            if (fixed.slot() >= 0 && fixed.slot() < slotCount) {
                inv.setItem(fixed.slot(), built);
            } else {
                autoItems.add(built);
            }
        }
        long seed = drawLootItems(spec, baseSeed, viewer, itemBuilder, autoItems, Math.min(spec.rolls(), slotCount));
        placeAutoItems(inv, spec, autoItems, seed);
    }

    private static void populatePattern(
            ContainerHandle inv, ContainerSpec spec, long seed,
            @Nullable Player viewer, BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder
    ) {
        PatternSpec pattern = Objects.requireNonNull(spec.pattern(), "pattern");
        MenuLayout grid = pattern.layout();
        boolean[] usedLoot = spec.uniqueLoot() && !spec.loot().isEmpty() ? new boolean[spec.loot().size()] : null;
        int limit = Math.min(inv.size(), grid.size());
        for (int slot = 0; slot < limit; slot++) {
            PatternBinding binding = pattern.bindings().get(grid.symbolAt(slot));
            if (binding == null) continue;
            ItemSpec itemSpec;
            if (binding instanceof FixedBinding fixed) {
                itemSpec = fixed.item();
            } else {
                seed = OneBlockProgress.splitMix64(seed);
                LootEntry picked = pickLootEntry(spec, seed, usedLoot);
                if (picked == null) continue;
                itemSpec = picked.item();
            }
            ItemStack built = itemBuilder.apply(itemSpec, viewer);
            if (!built.isEmpty()) inv.setItem(slot, built);
        }
    }

    private static long drawLootItems(
            ContainerSpec spec, long seed, @Nullable Player viewer,
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            List<ItemStack> out, int rolls
    ) {
        if (rolls <= 0 || spec.loot().isEmpty()) return seed;
        boolean[] used = spec.uniqueLoot() ? new boolean[spec.loot().size()] : null;
        for (int i = 0; i < rolls; i++) {
            seed = OneBlockProgress.splitMix64(seed);
            LootEntry picked = pickLootEntry(spec, seed, used);
            if (picked == null) break;
            ItemStack built = itemBuilder.apply(picked.item(), viewer);
            if (!built.isEmpty()) out.add(built);
        }
        return seed;
    }

    private static @Nullable LootEntry pickLootEntry(ContainerSpec spec, long seed, boolean @Nullable [] used) {
        List<LootEntry> loot = spec.loot();
        if (loot.isEmpty()) return null;
        if (used == null) return spec.pickLoot(seed);
        double eligible = 0.0D;
        for (int i = 0, n = loot.size(); i < n; i++) {
            if (!used[i]) eligible += loot.get(i).weight();
        }
        if (eligible <= 0.0D) return spec.pickLoot(seed);
        double target = OneBlockProgress.toUnitDouble(seed) * eligible;
        double acc = 0.0D;
        int chosen = -1;
        for (int i = 0, n = loot.size(); i < n; i++) {
            if (used[i]) continue;
            chosen = i;
            acc += loot.get(i).weight();
            if (target <= acc) break;
        }
        if (chosen < 0) return null;
        used[chosen] = true;
        return loot.get(chosen);
    }

    private static void placeAutoItems(
            ContainerHandle inv, ContainerSpec spec, List<ItemStack> items, long seed
    ) {
        if (items.isEmpty()) return;
        int slotCount = inv.size();
        if (spec.layout() == LayoutMode.CENTERED) {
            MenuKind kind = spec.menuKind();
            int[] slots = centeredSlots(kind.rows(), kind.columns(), items.size(), spec.spacing());
            for (int i = 0, n = items.size(); i < n; i++) {
                int target = i < slots.length ? slots[i] : -1;
                placeOrFallback(inv, target, items.get(i), slotCount);
            }
            return;
        }
        if (spec.layout() == LayoutMode.SEQUENTIAL) {
            for (ItemStack item : items) {
                placeOrFallback(inv, findFreeSlot(inv, 0, slotCount), item, slotCount);
            }
            return;
        }
        for (ItemStack item : items) {
            seed = OneBlockProgress.splitMix64(seed);
            int start = Math.floorMod(Long.hashCode(seed), slotCount);
            placeOrFallback(inv, findFreeSlot(inv, start, slotCount), item, slotCount);
        }
    }

    private static void placeOrFallback(ContainerHandle inv, int preferredSlot, ItemStack item, int slotCount) {
        if (preferredSlot >= 0 && preferredSlot < slotCount && isSlotFree(inv, preferredSlot)) {
            inv.setItem(preferredSlot, item);
            return;
        }
        int free = findFreeSlot(inv, Math.max(0, preferredSlot), slotCount);
        if (free >= 0) inv.setItem(free, item);
        else inv.insertAmount(item, item.getAmount());
    }

    private static boolean isSlotFree(ContainerHandle inv, int slot) {
        ItemStack cur = inv.getItem(slot);
        return cur == null || cur.isEmpty();
    }

    private static int findFreeSlot(ContainerHandle inv, int start, int slotCount) {
        for (int offset = 0; offset < slotCount; offset++) {
            int slot = (start + offset) % slotCount;
            if (isSlotFree(inv, slot)) return slot;
        }
        return -1;
    }

    /**
     * Computes horizontally and vertically centered, mirror-symmetric slot indices for {@code count}
     * items inside a {@code rows x cols} container grid.
     */
    static int[] centeredSlots(int rows, int cols, int count, CenterSpacing spacing) {
        if (rows <= 0 || cols <= 0 || count <= 0) return EMPTY_SLOTS;
        int n = Math.min(count, rows * cols);
        int usedRows = chooseRowCount(rows, cols, n, spacing);
        int[] rowIndices = symmetricAxis(rows, usedRows, spacing);
        int[] perRow = distributePerRow(usedRows, n);
        int[] result = new int[n];
        int pos = 0;
        for (int r = 0; r < usedRows; r++) {
            int rowBase = rowIndices[r] * cols;
            int[] colIndices = symmetricAxis(cols, perRow[r], spacing);
            for (int c : colIndices) {
                result[pos++] = rowBase + c;
            }
        }
        return result;
    }

    private static int chooseRowCount(int rows, int cols, int n, CenterSpacing spacing) {
        if (rows == 1) return 1;
        int minRows;
        if (spacing == CenterSpacing.SPREAD) {
            int spreadCap = Math.max(1, (cols + 1) / 2);
            minRows = n <= rows * spreadCap ? (n + spreadCap - 1) / spreadCap : (n + cols - 1) / cols;
        } else {
            minRows = (n + cols - 1) / cols;
        }
        minRows = Math.min(rows, minRows);
        if (minRows < rows && (minRows & 1) == 0 && (n & 1) == 1) {
            minRows++;
        }
        return minRows;
    }

    private static int[] distributePerRow(int usedRows, int total) {
        int[] perRow = new int[usedRows];
        int base = total / usedRows;
        int rem = total % usedRows;
        Arrays.fill(perRow, base);
        if (rem > 0) {
            int[] bonusRows = symmetricAxis(usedRows, rem, CenterSpacing.COMPACT);
            for (int idx : bonusRows) perRow[idx]++;
        }
        return perRow;
    }

    /** Symmetric 1D placement of {@code count} items across {@code length} cells. */
    static int[] symmetricAxis(int length, int count, CenterSpacing spacing) {
        if (count <= 0 || length <= 0) return EMPTY_SLOTS;
        int k = Math.min(count, length);
        boolean evenAxis = (length & 1) == 0;
        boolean evenCount = (k & 1) == 0;
        if (evenAxis && evenCount && spacing == CenterSpacing.SPREAD && k * 2 <= length) {
            return mirrorPairSpread(length, k);
        }
        if (spacing == CenterSpacing.SPREAD && (2 * k - 1) <= length) {
            return stridedAxis(length, k, 2);
        }
        if (!evenAxis && evenCount) {
            return splitAroundCenter(length / 2, k);
        }
        return stridedAxis(length, k, 1);
    }

    private static int[] mirrorPairSpread(int length, int count) {
        int[] out = new int[count];
        int half = count / 2;
        int[] left = symmetricAxis(length / 2, half, CenterSpacing.SPREAD);
        for (int i = 0; i < half; i++) {
            out[i] = left[i];
            out[count - 1 - i] = length - 1 - left[i];
        }
        return out;
    }

    private static int[] stridedAxis(int length, int count, int step) {
        int[] out = new int[count];
        int span = (count - 1) * step + 1;
        int start = (length - span) / 2;
        for (int i = 0; i < count; i++) out[i] = start + i * step;
        return out;
    }

    private static int[] splitAroundCenter(int mid, int count) {
        int[] out = new int[count];
        int half = count / 2;
        for (int i = 0; i < half; i++) {
            out[i] = mid - half + i;
            out[half + i] = mid + 1 + i;
        }
        return out;
    }
}

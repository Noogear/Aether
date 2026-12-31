package com.aether.sky.addon.oneblock.stage;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.math.SeedMath;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.LootKind;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.ContainerHandle;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/** Builds rewards and places them into a vault using menu geometry and the stage's deterministic draw order. */
@ThreadSafe
public final class OneBlockContainerLayout {

    /** Internal OneBlock enum {@code LayoutMode}. */
    public enum LayoutMode { RANDOM, CENTERED, PATTERN, SEQUENTIAL }

    /** Fixed reward item with optional explicit slot ({@code -1} delegates placement to the layout mode). */
    public record FixedItem(int slot, ItemSpec item) {
        public FixedItem {
            Objects.requireNonNull(item, "item");
            if (slot < -1) throw new IllegalArgumentException("Invalid fixed slot: " + slot);
        }
    }

    /** Symbol binding inside a {@link LayoutMode#PATTERN} grid. */
    public sealed interface PatternBinding permits FixedBinding, LootBinding {}

    /** Internal OneBlock record {@code FixedBinding}. */
    public record FixedBinding(ItemSpec item) implements PatternBinding {
        public FixedBinding { Objects.requireNonNull(item, "item"); }
    }

    /** Internal OneBlock record {@code LootBinding}. */
    public record LootBinding() implements PatternBinding {
        public static final LootBinding INSTANCE = new LootBinding();
    }

    /** Internal OneBlock record {@code PatternSpec}. */
    public record PatternSpec(MenuLayout layout, Map<Character, PatternBinding> bindings) {
        public PatternSpec {
            Objects.requireNonNull(layout, "layout");
            bindings = Map.copyOf(Objects.requireNonNull(bindings, "bindings"));
        }
    }

    private OneBlockContainerLayout() {}

    /** Populates {@code inv} deterministically according to {@code spec}'s layout mode and reward sources. */
    public static void populate(
            ContainerHandle inv,
            ContainerSpec spec,
            long baseSeed,
            @Nullable Player viewer,
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder
    ) {
        populate(inv, spec, baseSeed, viewer, itemBuilder, c -> true);
    }

    public static void populate(
            ContainerHandle inv,
            ContainerSpec spec,
            long baseSeed,
            @Nullable Player viewer,
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            Predicate<ConditionExpr> condTester
    ) {
        if (spec.layout() == LayoutMode.PATTERN && spec.pattern() != null) {
            populatePattern(inv, spec, baseSeed, viewer, itemBuilder, condTester);
            return;
        }
        int slotCount = inv.size();
        long seed = SeedMath.mix(baseSeed);
        int rolls = Math.min(spec.rolls().sample(seed), slotCount);
        List<ItemStack> autoItems = new ArrayList<>(spec.fixed().size() + rolls);
        for (FixedItem fixed : spec.fixed()) {
            ItemStack built = itemBuilder.apply(fixed.item(), viewer);
            if (built.isEmpty()) continue;
            if (fixed.slot() >= 0 && fixed.slot() < slotCount) {
                inv.setItem(fixed.slot(), built);
            } else {
                autoItems.add(built);
            }
        }
        seed = drawLootItems(spec, seed, viewer, itemBuilder, condTester, autoItems, rolls);
        placeAutoItems(inv, spec, autoItems, seed);
    }

    private static void populatePattern(
            ContainerHandle inv, ContainerSpec spec, long seed,
            @Nullable Player viewer, BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            Predicate<ConditionExpr> condTester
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
                seed = SeedMath.mix(seed);
                LootEntry picked = spec.pickLoot(seed, usedLoot, condTester);
                if (picked == null || picked.kind() != LootKind.ITEM) continue;
                seed = SeedMath.mix(seed);
                itemSpec = picked.resolveItem(seed);
                if (itemSpec == null) continue;
            }
            ItemStack built = itemBuilder.apply(itemSpec, viewer);
            if (!built.isEmpty()) inv.setItem(slot, built);
        }
    }

    private static long drawLootItems(
            ContainerSpec spec, long seed, @Nullable Player viewer,
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            Predicate<ConditionExpr> condTester, List<ItemStack> out, int rolls
    ) {
        if (rolls <= 0 || spec.loot().isEmpty()) return seed;
        boolean[] used = spec.uniqueLoot() ? new boolean[spec.loot().size()] : null;
        for (int i = 0; i < rolls; i++) {
            seed = SeedMath.mix(seed);
            LootEntry picked = spec.pickLoot(seed, used, condTester);
            if (picked == null) break;
            if (picked.kind() != LootKind.ITEM) continue;
            seed = SeedMath.mix(seed);
            ItemSpec resolved = picked.resolveItem(seed);
            if (resolved == null) continue;
            ItemStack built = itemBuilder.apply(resolved, viewer);
            if (!built.isEmpty()) out.add(built);
        }
        return seed;
    }

    private static void placeAutoItems(
            ContainerHandle inv, ContainerSpec spec, List<ItemStack> items, long seed
    ) {
        if (items.isEmpty()) return;
        int slotCount = inv.size();
        if (spec.layout() == LayoutMode.CENTERED) {
            int[] slots = MenuLayout.centeredSlots(spec.menuKind(), items.size(), spec.spacing());
            for (int i = 0, n = items.size(); i < n; i++) {
                int target = i < slots.length ? slots[i] : -1;
                placeOrFallback(inv, target, items.get(i), slotCount);
            }
            return;
        }
        for (ItemStack item : items) {
            int start = 0;
            if (spec.layout() == LayoutMode.RANDOM) {
                seed = SeedMath.mix(seed);
                start = Math.floorMod(Long.hashCode(seed), slotCount);
            }
            placeOrFallback(inv, start, item, slotCount);
        }
    }

    private static void placeOrFallback(ContainerHandle inv, int preferredSlot, ItemStack item, int slotCount) {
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
}

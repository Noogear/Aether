package com.aether.engine.item;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** 整单扣取或放入一种商品。跨异步边界只保留目标槽号和数量，提交前逐槽核对原始状态。 */
public record InventoryPlan(List<Slot> slots) {
    /** 单槽的预期原数量与提交数量，零表示空槽。 */
    public record Slot(int index, int before, int after) {
        public Slot {
            if (index < 0 || before < 0 || after < 0 || before == after) throw new IllegalArgumentException("Invalid slot change");
        }

        private boolean matches(@Nullable ItemStack item, ItemStack sample) {
            if (item == null || item.isEmpty()) return before == 0;
            return item.getAmount() == before && item.isSimilar(sample);
        }
    }

    public InventoryPlan {
        slots = List.copyOf(slots);
        if (slots.isEmpty()) throw new IllegalArgumentException("Empty plan");
        boolean take = slots.getFirst().before() > slots.getFirst().after();
        var used = new it.unimi.dsi.fastutil.ints.IntOpenHashSet(slots.size());
        for (var slot : slots) {
            if (!used.add(slot.index()) || (slot.before() > slot.after()) != take) throw new IllegalArgumentException("Mixed plan");
        }
    }

    public int delta() {
        int amount = 0;
        for (var slot : slots) amount = Math.addExact(amount, slot.after() - slot.before());
        return amount;
    }

    /** 负数扣取，正数按原版合堆优先。数量不足或空间不足时不返回局部操作。 */
    public static @Nullable InventoryPlan exact(Inventory inventory, ItemStack sample, int delta) {
        if (sample.isEmpty()) throw new IllegalArgumentException("Empty sample");
        if (delta == 0 || delta > 0 && !InventoryOps.accepts(inventory, sample)) return null;
        int limit = InventoryOps.storageLimit(inventory);
        int cap = InventoryOps.effectiveStackCap(inventory, sample);
        var changes = new ArrayList<Slot>();
        int left = matchStacks(inventory, sample, changes, delta, cap, limit);
        if (delta > 0) left = fillEmpty(inventory, changes, limit, cap, left);
        return left == 0 ? new InventoryPlan(changes) : null;
    }

    private static int matchStacks(Inventory inventory, ItemStack sample, List<Slot> changes, int delta, int cap, int limit) {
        int left = Math.absExact(delta);
        for (int i = 0; i < limit && left > 0; i++) {
            var item = inventory.getItem(i);
            if (item == null || item.isEmpty() || !item.isSimilar(sample)) continue;
            int count = item.getAmount();
            int move = Math.min(left, delta < 0 ? count : cap - count);
            if (move <= 0) continue;
            changes.add(new Slot(i, count, delta < 0 ? count - move : count + move));
            left -= move;
        }
        return left;
    }

    private static int fillEmpty(Inventory inventory, List<Slot> changes, int limit, int cap, int left) {
        for (int i = 0; i < limit && left > 0; i++) {
            var item = inventory.getItem(i);
            if (item != null && !item.isEmpty()) continue;
            int move = Math.min(left, cap);
            changes.add(new Slot(i, 0, move));
            left -= move;
        }
        return left;
    }

    /** 校验与提交必须在同一所属线程回调内完成，中间不调用外部逻辑。 */
    public boolean apply(Inventory inventory, ItemStack sample) {
        if (sample.isEmpty()) return false;
        if (slots.getFirst().after() > slots.getFirst().before() && !InventoryOps.accepts(inventory, sample)) return false;
        int limit = InventoryOps.storageLimit(inventory);
        int cap = InventoryOps.effectiveStackCap(inventory, sample);
        for (var slot : slots) {
            if (slot.index() >= limit || slot.after() > cap || !slot.matches(inventory.getItem(slot.index()), sample)) return false;
        }
        for (var slot : slots) {
            inventory.setItem(slot.index(), slot.after() == 0 ? null : sample.asQuantity(slot.after()));
        }
        return true;
    }
}

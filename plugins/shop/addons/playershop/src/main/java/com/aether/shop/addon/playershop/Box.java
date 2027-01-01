package com.aether.shop.addon.playershop;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.NativeContainers;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.shop.api.ShopItems;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.inventory.Inventory;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 只持有不可变数据，跨区块双箱的每个半箱都有独立坐标。 */
record Box(UUID id, UUID owner, @Nullable UUID island, Address address, Terms terms, long version) {
    record Address(UUID world, long main, long other, String type) {
        int x() { return PackedPos.blockX(main); }
        int y() { return PackedPos.blockY(main); }
        int z() { return PackedPos.blockZ(main); }
        long[] positions() { return main == other ? new long[]{main} : new long[]{main, other}; }
    }

    record Terms(String sample, CurrencyId coin, long buy, long sell, boolean paused) {
        Terms {
            if (!valid(buy, sell)) throw new IllegalArgumentException("Invalid shop prices");
        }

        static boolean valid(long buy, long sell) {
            return buy >= 0 && sell >= 0 && (buy > 0 || sell > 0) && (buy == 0 || sell <= buy);
        }
    }

    Box change(long buy, long sell, boolean paused) {
        return new Box(id, owner, island, address, new Terms(terms.sample(), terms.coin(), buy, sell, paused),
                Math.incrementExact(version));
    }

    Box reconcile(Address nextAddress) {
        return new Box(id, owner, island, nextAddress,
                new Terms(terms.sample(), terms.coin(), terms.buy(), terms.sell(), true),
                Math.incrementExact(version));
    }

    Box expand(long adjacent) {
        var a = address;
        if (a.main() != a.other() || PackedPos.blockY(adjacent) != a.y()
                || Math.abs(PackedPos.blockX(adjacent) - a.x()) + Math.abs(PackedPos.blockZ(adjacent) - a.z()) != 1) {
            throw new IllegalArgumentException("Expected adjacent half of single shop");
        }
        var both = new Address(a.world(), Math.min(a.main(), adjacent), Math.max(a.main(), adjacent), a.type());
        return new Box(id, owner, island, both, terms, Math.incrementExact(version));
    }

    static Address address(Block block, Inventory inventory) {
        var parts = parts(block.getWorld(), inventory);
        return new Address(block.getWorld().getUID(), Math.min(parts[0], parts[1]), Math.max(parts[0], parts[1]), block.getType().name());
    }

    /** 原版槽位顺序由朝向决定，与登记时的坐标排序不同。 */
    static long[] parts(World expected, Inventory inventory) {
        var positions = new LongArrayList(2);
        var kind = InventoryOps.forEachBlockPosition(inventory, (world, x, y, z) -> {
            if (!expected.equals(world)) throw new IllegalStateException("Mixed worlds");
            positions.add(PackedPos.packBlock(x, y, z));
        });
        if (kind != InventoryOps.ContainerKind.BLOCK || positions.isEmpty() || positions.size() > 2) {
            throw new IllegalArgumentException("Not a physical container");
        }
        return new long[]{positions.getLong(0), positions.getLong(positions.size() - 1)};
    }

    Inventory resolve(World world) {
        Block block = world.getBlockAt(address.x(), address.y(), address.z());
        var inventory = NativeContainers.physical(block);
        if (!address.equals(address(block, inventory))) {
            throw new IllegalStateException("Container changed " + id);
        }
        return inventory;
    }

    record Slot(int index, String payload) {}

    static List<Slot> contents(Inventory inventory) {
        var result = new ArrayList<Slot>();
        for (int i = 0; i < inventory.getSize(); i++) {
            var item = inventory.getItem(i);
            if (item != null && !item.isEmpty()) result.add(new Slot(i, ShopItems.encodeBundle(item, item.getAmount())));
        }
        return List.copyOf(result);
    }
}

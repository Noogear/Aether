package com.aether.shop.api;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.gameplay.player.ItemTransferLedger;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 箱子店使用的托管能力和区域查询。仅在总账与实物恢复后提供交易句柄。 */
public interface ShopStorage {
    /** 非岛屿坐标允许按保护提供者的决定开店。 */
    record Region(@Nullable UUID island, boolean trusted) {}

    /** 箱位版本、商品快照、交易数量在首次物理操作前固定，价格与收款人由持久店铺记录确定。 */
    record Offer(UUID operation, UUID box, long version, UUID player, boolean buying, String goods,
                 UUID world, long first, long second, com.aether.engine.item.InventoryPlan stock) {
        public Offer {
            int change = stock.delta();
            if (buying != (change < 0) || Math.absExact(change) > 99) throw new IllegalArgumentException("Invalid stock quantity");
            int size = first == second ? 27 : 54;
            for (var slot : stock.slots()) {
                if (slot.index() >= size) throw new IllegalArgumentException("Invalid container slot");
            }
        }

        public int quantity() { return Math.absExact(stock.delta()); }
    }

    /** 两次物理操作由扩展在正确的区域或实体线程执行，支付和裁决归商店核心。 */
    interface Exchange {
        CompletableFuture<Boolean> trade(Offer offer, java.util.function.Supplier<CompletableFuture<Boolean>> take,
                                         java.util.function.Supplier<CompletableFuture<Boolean>> deposit);
    }

    Registration bind(RegionLiquidationCoordinator coordinator);
    ItemTransferLedger custody();
    CompletableFuture<Exchange> ready();
    Region region(UUID owner, UUID world, int x, int z);
    CompletableFuture<@Nullable Boolean> committed(UUID island, UUID operation);
}

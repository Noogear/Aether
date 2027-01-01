package com.aether.shop.api;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.math.MoneyMath128;
import com.aether.engine.item.InventoryPlan;
import com.aether.gameplay.player.ItemTransferLedger;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** 箱子店使用的托管能力、统一准入、历史查询与区域服务。仅在总账与实物恢复后提供交易句柄。 */
public interface ShopStorage {
    /** 非岛屿坐标允许按保护提供者的决定开店。 */
    record Region(@Nullable UUID island, boolean trusted) {}

    /** 已结算的箱子商店交易记录（含实扣税额与批次载荷）。 */
    record Sale(boolean buying, long gross, long tax, String goods, long time) {}

    /** 箱位版本、单件样品、容器容量、库存变更计划与税率在首次物理操作前固定。 */
    record Offer(UUID operation, UUID box, long version, UUID player, boolean buying, String sample,
                 UUID world, long first, long second, int capacity, InventoryPlan stock, int taxPpm) {
        public static final int MAX_QUANTITY = 36 * 99;

        public Offer {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(box, "box");
            Objects.requireNonNull(player, "player");
            Objects.requireNonNull(sample, "sample");
            Objects.requireNonNull(world, "world");
            Objects.requireNonNull(stock, "stock");
            if (version < 1 || sample.isBlank() || sample.indexOf(':') >= 0) {
                throw new IllegalArgumentException("Invalid offer metadata");
            }
            int change = stock.delta();
            if (buying != (change < 0) || Math.absExact(change) > MAX_QUANTITY) {
                throw new IllegalArgumentException("Invalid stock quantity");
            }
            if (taxPpm < 0 || taxPpm >= MoneyMath128.PPM_ONE) {
                throw new IllegalArgumentException("Invalid container tax");
            }
            if (capacity < 1) throw new IllegalArgumentException("Invalid container capacity");
            for (var slot : stock.slots()) {
                if (slot.index() < 0 || slot.index() >= capacity) {
                    throw new IllegalArgumentException("Invalid container slot");
                }
            }
        }

        public int quantity() { return Math.absExact(stock.delta()); }
        public String goods() { return ShopItems.encodeBundle(sample, quantity()); }
    }

    /** 两次物理操作由扩展在正确的区域或实体线程执行，支付和裁决归商店核心。 */
    interface Exchange {
        CompletableFuture<Boolean> trade(Offer offer, Supplier<CompletableFuture<Boolean>> take,
                                         Supplier<CompletableFuture<Boolean>> deposit);
    }

    Registration bind(RegionLiquidationCoordinator coordinator);
    ItemTransferLedger custody();
    CompletableFuture<Exchange> ready();
    boolean canTrade(Player player);
    CompletableFuture<DatabasePool.Page<Sale>> boxHistory(UUID box, UUID owner, int offset, int limit);
    void recordLiquidationCheck(SqlSession session, UUID ticket, UUID box, UUID operation);
    Region region(UUID owner, UUID world, int x, int z);
    CompletableFuture<@Nullable Boolean> committed(UUID island, UUID operation);
}

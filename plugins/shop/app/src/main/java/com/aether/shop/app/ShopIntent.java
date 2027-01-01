package com.aether.shop.app;

import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.TxChannel;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopItems;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/** 重启只使用当时快照。商品被删除、改价或更换池后仍可独立完成原交易。 */
record ShopIntent(Ids ids, UUID player, Side side, String sample, int quantity, Phase phase) {
    enum Phase {
        INIT, TAKING_ITEM, HELD, PAYING, PENDING_RECONCILE, SETTLED, REFUNDING, ROLLED_BACK, FROZEN
    }

    record Ids(UUID op, UUID tx, UUID refund, @Nullable UUID withdrawal, @Nullable UUID delivery) {}

    record Order(MarketQuote quote, @Nullable UUID island, MarketResources resources, String sample,
                 @Nullable LedgerRoutingPolicy policy, List<ShopRewards.Rule> rewards, TxChannel channel) {
        String bundlePayload() { return ShopItems.encodeBundle(sample, quote.quantity()); }
    }

    UUID op() { return ids.op(); }
    boolean buying() { return side == Side.BUY; }
    String bundlePayload() { return ShopItems.encodeBundle(sample, quantity); }
}

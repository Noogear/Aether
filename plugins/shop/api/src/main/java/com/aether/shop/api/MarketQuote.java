package com.aether.shop.api;

import com.aether.gameplay.economy.CurrencyId;

import java.util.Map;
import java.util.UUID;
import java.util.Objects;

/** 玩家实际确认的总价，各币种均为最小货币单位。 */
public record MarketQuote(UUID operation, UUID player, String product, Side side, int quantity,
                          FundingMode funding, Map<CurrencyId, Long> amounts, UUID catalogEpoch, String planId) {
    /** 从玩家视角描述交易方向。 */
    public enum Side { BUY, SELL }
    /** ROUTED 使用服务器现行金库策略，WALLET_ONLY 显式指定个人钱包。 */
    public enum FundingMode { ROUTED, WALLET_ONLY }

    public MarketQuote {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(player);
        Objects.requireNonNull(product);
        Objects.requireNonNull(side);
        Objects.requireNonNull(funding);
        Objects.requireNonNull(catalogEpoch);
        if (planId.isBlank()) throw new IllegalArgumentException("Missing route");
        if (side == Side.SELL && funding == FundingMode.WALLET_ONLY) {
            throw new IllegalArgumentException("Income must use the routing policy");
        }
        amounts = Map.copyOf(amounts);
        if (quantity < 1 || amounts.isEmpty() || amounts.values().stream().anyMatch(v -> v <= 0)) {
            throw new IllegalArgumentException("Invalid trade quantity or price");
        }
    }
}

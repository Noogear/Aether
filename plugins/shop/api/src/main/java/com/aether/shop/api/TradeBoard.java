package com.aether.shop.api;

import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyId;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** 扩展只决定有效报价和到期时间。订单、扣款、票据和故障恢复由核心共同提交。 */
public sealed interface TradeBoard permits TradeBoard.Auction, TradeBoard.BuyOrder {
    /** 拍卖按整组出价，求购以单件计价。税率在创建时固定。 */
    record Terms(String sample, String keywords, CurrencyId currency, long price, long buyout, int quantity, int taxPpm) {
        public Terms {
            if (sample.isBlank() || price < 1 || quantity < 1 || buyout < 0 || taxPpm < 0 || taxPpm >= 1_000_000) {
                throw new IllegalArgumentException("Invalid terms");
            }
        }

        public long tax(long total) {
            return MoneyMath128.multiplyPpm(total, taxPpm, MoneyMath128.Rounding.FLOOR);
        }
    }

    /** 版本随每次成交推进，过期点击不允许在新价格上执行。 */
    record Position(long version, long expires, int remaining, long reserved, @Nullable UUID bidder) {}

    /** 可直接交给界面持有的不可变订单。 */
    record Listing(UUID id, ShopEscrow.Account account, UUID owner, Terms terms, Position position) {}

    /** 报价已包含防狙击延时。 */
    record Bid(long gross, boolean close, long expires) {}

    ShopEscrow.Account account();

    void validate(Terms terms);

    /** 竞价扩展独占出价、封顶和延长截止时间的规则。 */
    non-sealed interface Auction extends TradeBoard {
        @Override default ShopEscrow.Account account() { return ShopEscrow.Account.AUCTION; }
        Bid bid(Listing listing, long proposed, long now);
    }

    /** 求购扩展比较玩家最终收入。 */
    non-sealed interface BuyOrder extends TradeBoard {
        @Override default ShopEscrow.Account account() { return ShopEscrow.Account.BUY_ORDER; }
        boolean prefer(Listing listing, int count, long alternativeNet);
    }
}

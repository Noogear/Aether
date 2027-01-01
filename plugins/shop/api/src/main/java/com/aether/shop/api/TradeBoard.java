package com.aether.shop.api;

import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyId;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/** 扩展只决定有效报价和到期时间。订单、扣款、票据和故障恢复由核心共同提交。 */
public sealed interface TradeBoard permits TradeBoard.Auction, TradeBoard.BuyOrder {
    /** 拍卖按整组出价，求购以单件计价；sample 恒为单件样品载荷，税率在创建时固定。 */
    record Terms(String sample, String keywords, CurrencyId currency, long price, long buyout, int quantity, int taxPpm) {
        public Terms {
            Objects.requireNonNull(sample, "sample");
            Objects.requireNonNull(keywords, "keywords");
            Objects.requireNonNull(currency, "currency");
            if (sample.isBlank() || sample.indexOf(':') >= 0 || price < 1 || quantity < 1 || buyout < 0
                    || taxPpm < 0 || taxPpm >= MoneyMath128.PPM_ONE) {
                throw new IllegalArgumentException("Invalid terms");
            }
        }

        public long tax(long total) {
            return MoneyMath128.multiplyPpm(total, taxPpm, MoneyMath128.Rounding.FLOOR);
        }
    }

    /** 版本随每次成交推进，过期点击不允许在新价格上执行。 */
    record Position(long version, long expires, int remaining, long reserved, @Nullable UUID bidder) {
        public Position {
            if (version < 0 || remaining < 0 || reserved < 0) {
                throw new IllegalArgumentException("Invalid order position");
            }
        }
    }

    /** 可直接交给界面持有的不可变订单。 */
    record Listing(UUID id, ShopEscrow.Account account, UUID owner, Terms terms, Position position) {
        public Listing {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(account, "account");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(terms, "terms");
            Objects.requireNonNull(position, "position");
        }
    }

    /** 报价已包含防狙击延时。 */
    record Bid(long gross, boolean close, long expires) {
        public Bid {
            if (gross < 1) throw new IllegalArgumentException("Invalid bid amount");
        }
    }

    ShopEscrow.Account account();

    void validate(Terms terms);

    /** 竞价扩展独占出价、最低加价、上架手续费、封顶和延长截止时间的规则。 */
    non-sealed interface Auction extends TradeBoard {
        @Override default ShopEscrow.Account account() { return ShopEscrow.Account.AUCTION; }

        Bid bid(Listing listing, long proposed, long now);

        /** 返回当前状态下允许的最低合法出价（含一口价封顶）。 */
        long minimumBid(Listing listing);

        /** 上架拍品时一次性向系统税户收取的不可退手续费，0 表示免费上架。 */
        long listingFee(Terms terms);

        /** 最后防狙击顺延窗口（秒），0 表示关闭防狙击。 */
        long antiSnipeSeconds();
    }

    /** 求购扩展比较玩家最终收入。 */
    non-sealed interface BuyOrder extends TradeBoard {
        @Override default ShopEscrow.Account account() { return ShopEscrow.Account.BUY_ORDER; }

        boolean prefer(Listing listing, int count, long alternativeNet);
    }
}

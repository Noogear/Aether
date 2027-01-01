package com.aether.shop.api;

import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TxChannel;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 商店扩展的分户托管与非托管费用接口。调用方须在首次提交前持久化订单号、操作号与顺序号。 */
public interface ShopEscrow {
    /** 共用总账按业务隔离，订单终生只使用首次入账的币种。 */
    enum Account {
        AUCTION("escrow_auction", TxChannel.AUCTION),
        BUY_ORDER("escrow_buyorder", TxChannel.BUY_ORDER),
        CONTAINER("escrow_container", TxChannel.PLAYER_SHOP);

        private final String key;
        private final TxChannel channel;

        Account(String key, TxChannel channel) {
            this.key = key;
            this.channel = channel;
        }

        public String key() { return key; }
        public TxChannel channel() { return channel; }

        public static Account fromKey(String key) {
            for (var account : values()) if (account.key.equals(key)) return account;
            throw new IllegalArgumentException("Unknown escrow account " + key);
        }
    }

    /** 托管账本的五类状态变迁。 */
    enum Kind { FUND, FILL, CANCEL, BID, BUYOUT }

    /** 序号从零开始，失败后可用新操作号重试原序号。 */
    record Order(Account account, UUID id, long sequence, CurrencyId currency) {
        public Order {
            Objects.requireNonNull(account, "account");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(currency, "currency");
            if (sequence < 0) throw new IllegalArgumentException("Negative order sequence");
        }
    }

    /** 换标和一口价的原标持有人与卖家。前标退款和本次付款在同一凭据内。 */
    record Auction(@Nullable UUID previous, long reserved, UUID seller) {
        public Auction {
            Objects.requireNonNull(seller, "seller");
            if (reserved < 0 || (previous == null) != (reserved == 0)) {
                throw new IllegalArgumentException("Invalid auction handoff");
            }
        }
    }

    /** 托管资金分录的密封类型，每种变迁独立校验自身不变量。 */
    sealed interface Entry permits Entry.Fund, Entry.Fill, Entry.Cancel, Entry.Bid, Entry.Buyout {
        UUID operation();
        Order order();
        Kind kind();
        UUID party();
        long gross();
        long tax();
        long delta();
        default @Nullable Auction auction() { return null; }

        /** 首次向托管户入金（仅允许序号 0）。 */
        record Fund(UUID operation, Order order, UUID party, long gross) implements Entry {
            public Fund {
                Objects.requireNonNull(operation, "operation");
                Objects.requireNonNull(order, "order");
                Objects.requireNonNull(party, "party");
                if (order.sequence() != 0 || gross <= 0) throw new IllegalArgumentException("Invalid fund entry");
            }
            @Override public Kind kind() { return Kind.FUND; }
            @Override public long tax() { return 0; }
            @Override public long delta() { return gross; }
        }

        /** 从托管户释放货款给卖家并向系统税户扣税。 */
        record Fill(UUID operation, Order order, UUID party, long gross, long tax) implements Entry {
            public Fill {
                Objects.requireNonNull(operation, "operation");
                Objects.requireNonNull(order, "order");
                Objects.requireNonNull(party, "party");
                if (order.sequence() == 0 || gross <= 0 || tax < 0 || tax >= gross) {
                    throw new IllegalArgumentException("Invalid fill entry");
                }
            }
            @Override public Kind kind() { return Kind.FILL; }
            @Override public long delta() { return -gross; }
        }

        /** 撤单或流拍退还全部剩余本金给原入金方。 */
        record Cancel(UUID operation, Order order, UUID party, long gross) implements Entry {
            public Cancel {
                Objects.requireNonNull(operation, "operation");
                Objects.requireNonNull(order, "order");
                Objects.requireNonNull(party, "party");
                if (order.sequence() == 0 || gross <= 0) throw new IllegalArgumentException("Invalid cancel entry");
            }
            @Override public Kind kind() { return Kind.CANCEL; }
            @Override public long tax() { return 0; }
            @Override public long delta() { return -gross; }
        }

        /** 拍卖出价：差额入托管户并在同一凭据退还前一位出价人。 */
        record Bid(UUID operation, Order order, UUID party, long gross, Auction auction) implements Entry {
            public Bid {
                Objects.requireNonNull(operation, "operation");
                Objects.requireNonNull(order, "order");
                Objects.requireNonNull(party, "party");
                Objects.requireNonNull(auction, "auction");
                if (order.account() != Account.AUCTION || gross <= auction.reserved() || party.equals(auction.seller())) {
                    throw new IllegalArgumentException("Invalid bid entry");
                }
            }
            @Override public Kind kind() { return Kind.BID; }
            @Override public long tax() { return 0; }
            @Override public long delta() { return gross - auction.reserved(); }
        }

        /** 拍卖一口价：退还前标持有人并直接结清卖家净货款与系统税。 */
        record Buyout(UUID operation, Order order, UUID party, long gross, long tax, Auction auction) implements Entry {
            public Buyout {
                Objects.requireNonNull(operation, "operation");
                Objects.requireNonNull(order, "order");
                Objects.requireNonNull(party, "party");
                Objects.requireNonNull(auction, "auction");
                if (order.account() != Account.AUCTION || gross <= auction.reserved()
                        || party.equals(auction.seller()) || tax < 0 || tax >= gross) {
                    throw new IllegalArgumentException("Invalid buyout entry");
                }
            }
            @Override public Kind kind() { return Kind.BUYOUT; }
            @Override public long delta() { return -auction.reserved(); }
        }
    }

    /** 不可退的非托管业务费用（如拍卖上架费），直接入系统税户，不占用托管顺序号与托管余额。 */
    record Fee(UUID operation, Account account, UUID orderId, CurrencyId currency, UUID payer, long amount) {
        public Fee {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(account, "account");
            Objects.requireNonNull(orderId, "orderId");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(payer, "payer");
            if (amount <= 0) throw new IllegalArgumentException("Invalid fee amount");
        }
    }

    /** 同一操作重试始终返回原交易号。 */
    record Result(UUID ledgerTx, boolean committed) {}

    CompletableFuture<Result> post(Entry entry);

    CompletableFuture<Result> chargeFee(Fee fee);
}

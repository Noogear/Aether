package com.aether.shop.api;

import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TxChannel;

import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 商店扩展的分户资金接口。调用方须在首次提交前持久化订单号、操作号和顺序号。 */
public interface ShopEscrow {
    /** 共用总账按业务隔离，订单终生只使用首次入账的币种。 */
    enum Account {
        AUCTION("escrow_auction", TxChannel.AUCTION),
        BUY_ORDER("escrow_buyorder", TxChannel.BUY_ORDER),
        CONTAINER("escrow_container", TxChannel.PLAYER_SHOP),
        MAILBOX("escrow_mailbox", TxChannel.SYSTEM);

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

    /** 首次入金、部分结算和撤单退还剩余本金。 */
    enum Kind { FUND, FILL, CANCEL, BID, BUYOUT }

    /** 序号从零开始，失败后可用新操作号重试原序号。 */
    record Order(Account account, UUID id, long sequence, CurrencyId currency) {
        public Order {
            Objects.requireNonNull(account);
            Objects.requireNonNull(id);
            Objects.requireNonNull(currency);
            if (sequence < 0) throw new IllegalArgumentException("Negative order sequence");
        }
    }

    /** 换标和一口价的原标持有人与卖家。前标退款和本次付款在同一凭据内。 */
    record Auction(@Nullable UUID previous, long reserved, UUID seller) {}

    /** party 在入金与撤单时为原付款人，在成交时为收款人。 */
    record Entry(UUID operation, Order order, Kind kind, UUID party, long gross, long tax, @Nullable Auction auction) {
        public Entry(UUID operation, Order order, Kind kind, UUID party, long gross, long tax) {
            this(operation, order, kind, party, gross, tax, null);
        }

        public long delta() {
            return switch (kind) {
                case FUND -> gross;
                case FILL, CANCEL -> -gross;
                case BID -> gross - Objects.requireNonNull(auction).reserved();
                case BUYOUT -> -Objects.requireNonNull(auction).reserved();
            };
        }

        public Entry {
            Objects.requireNonNull(operation);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(party);
            if (auction != null) {
                if (order.account() != Account.AUCTION || (kind != Kind.BID && kind != Kind.BUYOUT)
                        || auction.reserved() < 0 || auction.reserved() >= gross || party.equals(auction.seller())
                        || (auction.previous() == null) != (auction.reserved() == 0)) {
                    throw new IllegalArgumentException("Invalid bid");
                }
            } else if (kind == Kind.BID || kind == Kind.BUYOUT || (kind == Kind.FUND) != (order.sequence() == 0)) throw new IllegalArgumentException("Invalid funding sequence");
            if (gross <= 0 || tax < 0 || tax >= gross || (kind != Kind.FILL && kind != Kind.BUYOUT && tax != 0)) {
                throw new IllegalArgumentException("Invalid escrow amounts");
            }
        }
    }

    /** 同一操作重试始终返回原交易号。 */
    record Result(UUID ledgerTx, boolean committed) {}

    CompletableFuture<Result> post(Entry entry);
}

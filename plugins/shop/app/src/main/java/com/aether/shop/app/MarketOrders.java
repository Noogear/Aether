package com.aether.shop.app;

import com.aether.core.db.SqlSession;
import com.aether.shop.api.ShopEscrow;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopEscrow.Entry;
import com.aether.shop.api.ShopEscrow.Fee;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.TradeBoard;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.api.TradeBoard.Position;
import com.aether.shop.api.TradeBoard.Terms;
import com.aether.shop.app.BasketSettlement.Held;
import com.aether.shop.app.OrderJournal.Step;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** 预留覆盖报价到凭据确认的整个异步链。未决操作在数据库保留占用，直到恢复程序核实回执。 */
record MarketOrders(TradeBoard rules, OrderJournal book, EscrowJournal escrow,
                    ResourceReservationManager resources, IntSupplier cap) {
    CompletableFuture<Boolean> create(UUID op, Listing listing, @Nullable Held goods) {
        check(listing);
        var t = listing.terms();
        rules.validate(t);
        var p = listing.position();
        if (p.version() != 0 || p.remaining() != t.quantity() || p.reserved() != 0 || p.bidder() != null) {
            throw new IllegalArgumentException("Invalid new order");
        }
        if (listing.account() == Account.AUCTION) {
            String expected = ShopItems.encodeBundle(t.sample(), t.quantity());
            if (!Objects.requireNonNull(goods).stack().payload().equals(expected)) throw new StaleOffer("auction sample");
            long fee = listingFee(t);
            var step = new Step(op, listing, p, null, listing.owner(), goods, true);
            if (fee > 0) {
                var charge = new Fee(op, Account.AUCTION, listing.id(), t.currency(), listing.owner(), fee);
                return submit(step, null, charge, true, null);
            }
            return submit(step, null, null, true, null);
        }
        long gross = Math.multiplyExact(t.price(), t.quantity());
        var next = new Position(1, p.expires(), p.remaining(), gross, null);
        return submit(new Step(op, listing, next, null, null, null, true),
                new Entry.Fund(op, money(listing), listing.owner(), gross), null, true, null);
    }

    long minimumBid(Listing listing) { return auctionRules().minimumBid(listing); }

    long listingFee(Terms terms) { return Math.max(0L, auctionRules().listingFee(terms)); }

    long antiSnipeSeconds() { return Math.max(0L, auctionRules().antiSnipeSeconds()); }

    private TradeBoard.Auction auctionRules() {
        if (rules instanceof TradeBoard.Auction auction) return auction;
        throw new IllegalStateException("Auction rules unavailable");
    }

    TradeBoard.Bid validateBid(Listing listing, UUID actor, long proposed) {
        check(listing);
        if (listing.owner().equals(actor) || !(rules instanceof TradeBoard.Auction auction)) throw new StaleOffer("own bid");
        return auction.bid(listing, proposed, System.currentTimeMillis());
    }

    CompletableFuture<Boolean> bid(UUID op, Listing listing, UUID actor, long proposed) {
        var bid = validateBid(listing, actor, proposed);
        var p = listing.position();
        var terms = listing.terms();
        var next = new Position(p.version() + 1, bid.expires(), bid.close() ? 0 : p.remaining(),
                bid.close() ? 0 : bid.gross(), actor);
        var step = new Step(op, listing, next, bid.close() ? actor : null, null, null, false);
        var swap = new ShopEscrow.Auction(p.bidder(), p.reserved(), listing.owner());
        Entry entry = bid.close()
                ? new Entry.Buyout(op, money(listing), actor, bid.gross(), terms.tax(bid.gross()), swap)
                : new Entry.Bid(op, money(listing), actor, bid.gross(), swap);
        return submit(step, entry, null, true, null);
    }

    CompletableFuture<Boolean> fill(UUID op, Listing listing, UUID seller, int count, Held goods,
                                    ShopIntent.@Nullable Order market) {
        validateFill(listing, seller, count);
        var p = listing.position();
        var t = listing.terms();
        long gross = Math.multiplyExact(t.price(), count);
        var next = new Position(p.version() + 1, p.expires(), p.remaining() - count, p.reserved() - gross, null);
        var step = new Step(op, listing, next, listing.owner(), seller, goods, false);
        return submit(step, new Entry.Fill(op, money(listing), seller, gross, t.tax(gross)), null, true, market);
    }

    void validateFill(Listing listing, UUID seller, int count) {
        check(listing);
        var p = listing.position();
        if (listing.account() != Account.BUY_ORDER || listing.owner().equals(seller)
                || p.expires() <= System.currentTimeMillis() || count <= 0 || count > p.remaining()) {
            throw new StaleOffer("invalid fill");
        }
    }

    CompletableFuture<Boolean> close(UUID op, Listing listing, @Nullable UUID actor, boolean admin) {
        check(listing);
        var p = listing.position();
        boolean expiry = actor == null;
        validateWithdrawal(listing, actor, admin);
        var next = new Position(p.version() + 1, p.expires(), 0, 0, null);
        boolean award = expiry && p.bidder() != null;
        UUID recipient = award ? p.bidder() : listing.owner();
        var step = new Step(op, listing, next, listing.account() == Account.AUCTION ? recipient : null, null, null, false);
        if (p.reserved() == 0) return submit(step, null, null, false, null);
        UUID payer = p.bidder() == null ? listing.owner() : p.bidder();
        Entry entry = award
                ? new Entry.Fill(op, money(listing), listing.owner(), p.reserved(), listing.terms().tax(p.reserved()))
                : new Entry.Cancel(op, money(listing), payer, p.reserved());
        return submit(step, entry, null, false, null);
    }

    static void validateWithdrawal(Listing listing, @Nullable UUID actor, boolean admin) {
        if (actor == null) {
            if (listing.position().expires() > System.currentTimeMillis()) throw new StaleOffer("active");
        } else if (!admin && (!actor.equals(listing.owner()) || listing.position().bidder() != null)) {
            throw new StaleOffer("cancel");
        }
    }

    private void check(Listing listing) {
        if (listing.account() != rules.account() || !escrow.available(listing.account())) throw new StaleOffer("closed");
    }

    private static ShopEscrow.Order money(Listing listing) {
        return new ShopEscrow.Order(listing.account(), listing.id(), listing.position().version(), listing.terms().currency());
    }

    private CompletableFuture<Boolean> submit(Step step, @Nullable Entry entry, @Nullable Fee fee, boolean timed,
                                              ShopIntent.@Nullable Order market) {
        var order = step.order();
        var keys = step.creating() ? List.of("seller:" + order.account() + order.owner(), "listing:" + order.id())
                : List.of("listing:" + order.id());
        if (market != null) {
            var all = new ArrayList<>(keys);
            all.addAll(market.resources().keys());
            keys = all;
        }
        Consumer<SqlSession> stage = s -> {
            if (timed && System.currentTimeMillis() >= order.position().expires()) throw new StaleOffer("expired");
            if (market != null) market.resources().reserveMatch(s, market.quote());
            book.stage(s, step, cap.getAsInt());
        };
        return resources.submit(keys, () -> {
            if (entry != null) return escrow.post(entry, stage).thenApply(ShopEscrow.Result::committed);
            if (fee != null) return escrow.chargeFee(fee, stage).thenApply(ShopEscrow.Result::committed);
            return book.pool().writeAsync(s -> {
                stage.accept(s);
                OrderJournal.finish(s, book.items(), step.op(), true);
                return true;
            });
        });
    }
}

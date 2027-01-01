package com.aether.shop.addon.auction;

import com.aether.shop.api.TradeBoard;

/** 跨入一口价的报价直接按一口价执行，竞价最后三十秒将结束时间顺延。 */
final class AuctionRules implements TradeBoard.Auction {
    @Override public void validate(Terms terms) {
        if (terms.buyout() != 0 && terms.buyout() < terms.price()) throw new IllegalArgumentException("Buyout below minimum");
    }

    @Override public Bid bid(Listing listing, long proposed, long now) {
        var position = listing.position();
        var terms = listing.terms();
        if (now >= position.expires() || proposed <= position.reserved() || proposed < terms.price()) {
            throw new IllegalArgumentException("Stale bid");
        }
        if (terms.buyout() != 0 && proposed >= terms.buyout()) return new Bid(terms.buyout(), true, position.expires());
        return new Bid(proposed, false, Math.max(position.expires(), Math.addExact(now, 30_000L)));
    }
}

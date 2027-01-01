package com.aether.shop.addon.buyorders;

import com.aether.shop.api.TradeBoard;

/** 比较同币同数量的整笔税后金额，平价保留官服路线。 */
final class BuyOrderRules implements TradeBoard.BuyOrder {
    @Override public void validate(Terms terms) {
        if (terms.buyout() != 0) throw new IllegalArgumentException("Buy order cannot have buyout");
        Math.multiplyExact(terms.price(), terms.quantity());
    }

    @Override public boolean prefer(Listing listing, int count, long alternativeNet) {
        if (count < 1 || count > listing.position().remaining()) return false;
        long amount = Math.multiplyExact(listing.terms().price(), count);
        return amount - listing.terms().tax(amount) > alternativeNet;
    }
}

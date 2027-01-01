package com.aether.shop.addon.auction;

import com.aether.shop.api.ShopEscrow;
import com.aether.shop.api.TradeBoard;
import com.aether.gameplay.economy.CurrencyId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AuctionRulesTest {
    @Test void buyoutIsOneDecisionAndLowerBidsExtendDeadline() {
        var rules = new AuctionRules();
        var row = new TradeBoard.Listing(UUID.randomUUID(), ShopEscrow.Account.AUCTION, UUID.randomUUID(),
                new TradeBoard.Terms("item", "item", CurrencyId.COINS, 100, 200, 1, 0),
                new TradeBoard.Position(1, 5000, 1, 120, UUID.randomUUID()));
        assertThrows(IllegalArgumentException.class, () -> rules.bid(row, 120, 30));
        assertEquals(new TradeBoard.Bid(140, false, 30030), rules.bid(row, 140, 30));
        assertEquals(new TradeBoard.Bid(200, true, 5000), rules.bid(row, 300, 30));
        assertThrows(IllegalArgumentException.class, () -> rules.bid(row, 200, 5000));
    }
}

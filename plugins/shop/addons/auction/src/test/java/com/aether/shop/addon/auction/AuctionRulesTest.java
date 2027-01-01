package com.aether.shop.addon.auction;

import com.aether.core.config.YamlLoader;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.shop.api.ShopEscrow;
import com.aether.shop.api.TradeBoard;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class AuctionRulesTest {
    private AuctionRules.Config bundledConfig() throws Exception {
        try (var stream = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(stream);
            var yaml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return AuctionRules.CODEC.decodeOrThrow(YamlLoader.parseString(yaml));
        }
    }

    @Test void buyoutIsOneDecisionAndLowerBidsExtendDeadline() throws Exception {
        var cfg = bundledConfig();
        var rules = new AuctionRules(() -> cfg);
        var row = new TradeBoard.Listing(UUID.randomUUID(), ShopEscrow.Account.AUCTION, UUID.randomUUID(),
                new TradeBoard.Terms("item", "item", CurrencyId.COINS, 100, 200, 1, 0),
                new TradeBoard.Position(1, 5000, 1, 120, UUID.randomUUID()));
        assertThrows(IllegalArgumentException.class, () -> rules.bid(row, 120, 30));
        assertEquals(new TradeBoard.Bid(140, false, 30030), rules.bid(row, 140, 30));
        assertEquals(new TradeBoard.Bid(200, true, 5000), rules.bid(row, 300, 30));
        assertThrows(IllegalArgumentException.class, () -> rules.bid(row, 200, 5000));
    }

    @Test void configurableIncrementBuyoutCapAntiSnipeAndListingFee() throws Exception {
        var loaded = bundledConfig();
        assertEquals(new AuctionRules.Config(500, 1, 30, 0, 0), loaded);

        var custom = new AuctionRules(() -> new AuctionRules.Config(1000, 5, 0, 20_000, 10));
        var terms = new TradeBoard.Terms("item", "item", CurrencyId.COINS, 1000, 1050, 1, 0);
        assertEquals(20L, custom.listingFee(terms));
        assertEquals(10L, custom.listingFee(new TradeBoard.Terms("item", "item", CurrencyId.COINS, 100, 0, 1, 0)));
        var bidded = new TradeBoard.Listing(UUID.randomUUID(), ShopEscrow.Account.AUCTION, UUID.randomUUID(),
                terms, new TradeBoard.Position(1, 5000, 1, 1000, UUID.randomUUID()));
        assertEquals(1050L, custom.minimumBid(bidded));
        assertThrows(IllegalArgumentException.class, () -> custom.bid(bidded, 1040, 100));
        assertEquals(new TradeBoard.Bid(1050, true, 5000), custom.bid(bidded, 1050, 100));
        var open = new TradeBoard.Listing(UUID.randomUUID(), ShopEscrow.Account.AUCTION, UUID.randomUUID(),
                new TradeBoard.Terms("item", "item", CurrencyId.COINS, 100, 0, 1, 0),
                new TradeBoard.Position(1, 5000, 1, 100, UUID.randomUUID()));
        assertEquals(110L, custom.minimumBid(open));
        assertEquals(new TradeBoard.Bid(110, false, 5000), custom.bid(open, 110, 4990));
    }
}

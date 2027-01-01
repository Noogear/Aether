package com.aether.shop.addon.buyorders;

import com.aether.shop.api.ShopEscrow;
import com.aether.shop.api.TradeBoard;
import com.aether.gameplay.economy.CurrencyId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class BuyOrderRulesTest {
    @Test void grossAdvantageIsNotNetAdvantageAndNoOverfill() {
        var rules = new BuyOrderRules();
        var row = new TradeBoard.Listing(UUID.randomUUID(), ShopEscrow.Account.BUY_ORDER, UUID.randomUUID(),
                new TradeBoard.Terms("sample", "sample", CurrencyId.COINS, 101, 0, 3, 50000),
                new TradeBoard.Position(1, 99, 2, 202, null));
        assertFalse(rules.prefer(row, 1, 100));
        assertFalse(rules.prefer(row, 1, 96));
        assertTrue(rules.prefer(row, 2, 191));
        assertFalse(rules.prefer(row, 3, 1));
    }
}

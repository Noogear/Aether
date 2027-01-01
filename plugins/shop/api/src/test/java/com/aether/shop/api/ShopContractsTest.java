package com.aether.shop.api;

import com.aether.engine.item.InventoryPlan;
import com.aether.gameplay.economy.CurrencyId;
import org.bukkit.GameMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class ShopContractsTest {
    @Test void sealedEscrowEntriesAndFeesEnforceStrictInvariants() {
        var order0 = new ShopEscrow.Order(ShopEscrow.Account.BUY_ORDER, UUID.randomUUID(), 0, CurrencyId.COINS);
        var order1 = new ShopEscrow.Order(ShopEscrow.Account.BUY_ORDER, order0.id(), 1, CurrencyId.COINS);
        var auctionOrder = new ShopEscrow.Order(ShopEscrow.Account.AUCTION, UUID.randomUUID(), 0, CurrencyId.COINS);
        var seller = UUID.randomUUID();
        var buyer = UUID.randomUUID();

        var fund = new ShopEscrow.Entry.Fund(UUID.randomUUID(), order0, buyer, 100);
        assertEquals(100L, fund.delta());
        assertThrows(IllegalArgumentException.class, () -> new ShopEscrow.Entry.Fund(UUID.randomUUID(), order1, buyer, 100));

        var fill = new ShopEscrow.Entry.Fill(UUID.randomUUID(), order1, seller, 100, 10);
        assertEquals(-100L, fill.delta());
        assertThrows(IllegalArgumentException.class, () -> new ShopEscrow.Entry.Fill(UUID.randomUUID(), order0, seller, 100, 10));
        assertThrows(IllegalArgumentException.class, () -> new ShopEscrow.Entry.Fill(UUID.randomUUID(), order1, seller, 100, 100));

        var bid = new ShopEscrow.Entry.Bid(UUID.randomUUID(), auctionOrder, buyer, 50, new ShopEscrow.Auction(null, 0, seller));
        assertEquals(50L, bid.delta());
        assertThrows(IllegalArgumentException.class, () -> new ShopEscrow.Entry.Bid(UUID.randomUUID(), auctionOrder, seller, 50,
                new ShopEscrow.Auction(null, 0, seller)));

        var fee = new ShopEscrow.Fee(UUID.randomUUID(), ShopEscrow.Account.AUCTION, auctionOrder.id(), CurrencyId.COINS, seller, 25);
        assertEquals(25L, fee.amount());
        assertThrows(IllegalArgumentException.class, () -> new ShopEscrow.Fee(UUID.randomUUID(), ShopEscrow.Account.AUCTION,
                auctionOrder.id(), CurrencyId.COINS, seller, 0));
    }

    @Test void storageOfferAndAccessPolicyValidateCanonicalConstraints() {
        var plan = new InventoryPlan(List.of(
                new InventoryPlan.Slot(0, 64, 0),
                new InventoryPlan.Slot(1, 64, 0)));
        var offer = new ShopStorage.Offer(UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(), true,
                "stone_b64", UUID.randomUUID(), 0, 0, 27, plan, 25_000);
        assertEquals(128, offer.quantity());
        assertEquals("128:stone_b64", offer.goods());
        assertThrows(IllegalArgumentException.class, () -> new ShopStorage.Offer(UUID.randomUUID(), UUID.randomUUID(), 1,
                UUID.randomUUID(), true, "128:stone_b64", UUID.randomUUID(), 0, 0, 27, plan, 0));
        assertThrows(IllegalArgumentException.class, () -> new ShopStorage.Offer(UUID.randomUUID(), UUID.randomUUID(), 1,
                UUID.randomUUID(), true, "stone_b64", UUID.randomUUID(), 0, 0, 1, plan, 0));

        assertTrue(ShopAccess.canTrade(GameMode.SURVIVAL, false, false, false));
        assertTrue(ShopAccess.canTrade(GameMode.ADVENTURE, false, false, false));
        assertFalse(ShopAccess.canTrade(GameMode.SPECTATOR, true, true, true));
        assertFalse(ShopAccess.canTrade(GameMode.CREATIVE, false, false, true));
        assertFalse(ShopAccess.canTrade(GameMode.CREATIVE, false, true, false));
        assertTrue(ShopAccess.canTrade(GameMode.CREATIVE, false, true, true));
        assertTrue(ShopAccess.canTrade(GameMode.CREATIVE, true, false, false));
    }
}

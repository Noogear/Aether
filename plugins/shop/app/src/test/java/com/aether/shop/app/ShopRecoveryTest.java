package com.aether.shop.app;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.UncheckedSqlException;
import com.aether.gameplay.economy.*;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.PreTradeEvent;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopEscrow;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopEscrow.Entry;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.app.ShopIntent.Phase;
import com.aether.shop.domain.TradePrice;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class ShopRecoveryTest extends ShopFixture {
    @Test void commandDispatchDependsOnDeliveryAndReplaysOnlyExplicitlyRepeatableWork() {
        var rule = ShopRewards.RULE.decodeOrThrow(YamlLoader.parseString(
                "action: 'console: grant {var.player} {var.quantity} {var.reward}'\nreplayable: false"));
        assertThrows(IllegalArgumentException.class, () -> ShopRewards.RULE.decodeOrThrow(
                YamlLoader.parseString("action: 'console: say hello'")));
        var purchase = order(Side.BUY);
        var withRewards = new Order(purchase.quote(), null, purchase.resources(), purchase.sample(), null,
                List.of(rule, new ShopRewards.Rule(rule.command(), true)), TxChannel.SHOP);
        var paid = shop.trade(withRewards, null, () -> CompletableFuture.completedFuture(true)).join();
        assertTrue(ShopRewards.next(journal.pool()).isEmpty());
        assertTrue(shop.claim(player, paid.ids().delivery(), _ -> CompletableFuture.completedFuture(true)).join());
        var tasks = ShopRewards.next(journal.pool());
        assertEquals(2, tasks.size());
        for (var task : tasks) {
            assertEquals("grant " + player + " 1 " + task.id(), task.command());
            assertTrue(ShopRewards.claim(journal.pool(), task));
            assertFalse(ShopRewards.claim(journal.pool(), task));
        }
        restart();
        assertEquals(List.of(tasks.getLast()), ShopRewards.next(journal.pool()));
        assertTrue(ShopAudit.detail(journal, paid.op()).getLast().values().getLast().toString().contains("REWARD_REVIEW"));
        var held = UUID.fromString(tasks.getFirst().id());
        assertTrue(ShopRewards.review(journal.pool(), held, "operator", false));
        assertFalse(ShopRewards.review(journal.pool(), held, "operator", true));
        assertTrue(ShopRewards.claim(journal.pool(), tasks.getLast()));
        ShopRewards.finish(journal.pool(), tasks.getLast(), true);
        restart();
        assertTrue(ShopRewards.next(journal.pool()).isEmpty());
    }

    @Test void beforeIncomeUnknownWithdrawalFreezesButConfirmedRemovalReturnsOnce() {
        var unclear = journal.begin(order(Side.SELL), null);
        var held = journal.taken(journal.begin(order(Side.SELL), null), true);
        var notTaken = journal.taken(journal.begin(order(Side.SELL), null), false);
        assertEquals(State.VOID, journal.items().findById(notTaken.ids().withdrawal()).join().state());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        restart();
        restart();
        var ticket = unclear.ids().withdrawal();
        assertEquals(Phase.FROZEN, journal.load(unclear.op()).phase());
        assertEquals(State.FROZEN, journal.items().findById(ticket).join().state());
        assertEquals(Phase.ROLLED_BACK, journal.load(held.op()).phase());
        assertEquals(1, journal.items().readyForOwner(player).join().size());
        assertTrue(journal.review(ticket, false, "reviewer").applied());
        assertFalse(journal.review(ticket, true, "another").applied());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
    }

    @Test void durableDebitAndFailedLocalCommitRecoverOneEntitlement() {
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER crash BEFORE INSERT ON shop_items WHEN NEW.state='READY'
                BEGIN SELECT RAISE(ABORT,'interrupted delivery'); END
                """));
        var order = order(Side.BUY);
        assertThrows(CompletionException.class, () -> shop.trade(order, null, () -> CompletableFuture.completedFuture(true)).join());
        var pending = journal.load(order.quote().operation());
        assertEquals(Phase.PENDING_RECONCILE, pending.phase());
        assertNotNull(ledger.durableReceipt(pending.ids().tx()).join());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER crash"));
        restart();
        var ticket = journal.load(pending.op()).ids().delivery();
        assertTrue(ShopAudit.detail(journal, pending.op()).stream().anyMatch(line -> line.values().contains("coins 120")));
        assertNotNull(ticket);
        restart();
        assertEquals(ticket, journal.load(pending.op()).ids().delivery());
        assertEquals(880, ledger.balanceMinor(wallet, coin));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
        assertThrows(RuntimeException.class, () -> journal.begin(order, null));
        assertThrows(RuntimeException.class, () -> journal.begin(order(Side.BUY), null));
    }

    @Test void lostDeliveryAcknowledgementCannotReissueOrRefundWithoutReview() {
        var paid = shop.trade(order(Side.BUY), null, () -> CompletableFuture.completedFuture(true)).join();
        var item = paid.ids().delivery();
        assertTrue(journal.items().transition(item, State.READY, State.GIVING, "owner").join());
        restart();
        assertEquals(State.FROZEN, journal.items().findById(item).join().state());
        assertFalse(shop.claim(player, item, v -> fail()).join());
        assertThrows(CompletionException.class, () -> shop.refund(paid.op(), "admin").join());
        assertTrue(journal.review(item, true, "admin").applied());
        assertFalse(shop.claim(UUID.randomUUID(), item, v -> fail()).join());
        assertFalse(shop.claim(player, item, v -> CompletableFuture.completedFuture(false)).join());
        var attempts = new AtomicInteger();
        var first = shop.claim(player, item, v -> CompletableFuture.completedFuture(attempts.incrementAndGet() == 1));
        var second = shop.claim(player, item, v -> CompletableFuture.completedFuture(attempts.incrementAndGet() == 1));
        assertNotEquals(first.join(), second.join());
        assertEquals(1, attempts.get());
        assertFalse(journal.review(item, true, "admin").applied());
        assertEquals(State.DONE, journal.items().findById(item).join().state());
    }

    @Test void rejectedRefundRestoresOriginalEntitlementWithoutIssuingAnotherTicket() {
        var purchase = shop.trade(order(Side.BUY), null, () -> CompletableFuture.completedFuture(true)).join();
        ledger.setBalance(UUID.randomUUID(), "test", player, wallet, coin, 100000, "at cap");
        var rejected = shop.refund(purchase.op(), "admin").join();
        assertEquals(Phase.SETTLED, rejected.phase());
        restart();
        var tickets = journal.items().readyForOwner(player).join();
        assertEquals(1, tickets.size());
        assertEquals(purchase.ids().delivery(), tickets.getFirst().id());
        assertEquals(100000, ledger.balanceMinor(wallet, coin));
    }

    @Test void walletOnlyMultiCurrencyAndRefundSurviveRestart() {
        var quote = new MarketQuote(UUID.randomUUID(), player, "stone", Side.BUY, 1, FundingMode.WALLET_ONLY,
                Map.of(coin, 100L, dust, 7L), UUID.randomUUID(), "direct");
        var order = new Order(quote, null, allocation("pool", 1), "snapshot", null, List.of(), TxChannel.SHOP);
        var paid = shop.trade(order, null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(900, ledger.balanceMinor(wallet, coin));
        assertEquals(993, ledger.balanceMinor(wallet, dust));
        assertThrows(UncheckedSqlException.class, () -> journal.begin(new Order(quote, null, allocation("other", 10), "snapshot", null, List.of(), TxChannel.SHOP), null));
        var refund = journal.startRefund(paid.op(), "admin");
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        var receipt = ledger.durableReceipt(paid.ids().tx()).join();
        var reversal = new LedgerTransfer(refund.ids().refund(), TxChannel.REFUND, "AetherShop", player,
                receipt.refundAllLegs(ledger.currencies()), paid.op().toString());
        assertTrue(ledger.submit(reversal).join().isCommitted());
        restart();
        restart();
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
        assertEquals(1000, ledger.balanceMinor(wallet, dust));
        assertEquals(Phase.ROLLED_BACK, journal.load(paid.op()).phase());
        assertThrows(CompletionException.class, () -> shop.refund(paid.op(), "admin").join());
        assertEquals(Phase.INIT, journal.begin(order(Side.BUY), null).phase());
    }

    @Test void saleRejectIsAtomicAndExactTakenItemBecomesClaimable() {
        var quote = new MarketQuote(UUID.randomUUID(), player, "stone", Side.SELL, 1, FundingMode.ROUTED,
                Map.of(coin, 100L, dust, 100000L), UUID.randomUUID(), "direct");
        var order = new Order(quote, null, allocation("pool", 1), "exact", null, List.of(), TxChannel.SHOP);
        var result = shop.trade(order, null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(Phase.ROLLED_BACK, result.phase());
        assertEquals("1:exact", journal.items().findById(result.ids().delivery()).join().payload());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
        assertEquals(1000, ledger.balanceMinor(wallet, dust));
        var sold = shop.trade(order(Side.SELL), null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(Phase.SETTLED, sold.phase());
        assertNull(sold.ids().delivery());
        assertEquals(1120, ledger.balanceMinor(wallet, coin));
    }

    @Test void noReceiptReleasesReservedStockWithoutGivingGoods() {
        var intent = journal.begin(order(Side.BUY), null);
        journal.paying(intent, LedgerTransfer.burn(intent.ids().tx(), TxChannel.SHOP, "test", player, wallet,
                ledger.currencies().require(coin), 120L, "test"));
        restart();
        assertEquals(Phase.ROLLED_BACK, journal.load(intent.op()).phase());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertEquals(Phase.INIT, journal.begin(order(Side.BUY), null).phase());
    }

    private CompositePoolQuoter price(ShopCatalog catalog, String key, Side side, int count) {
        var query = new CompositePoolQuoter.Query(UUID.randomUUID(), player, key, side, count,
                System.currentTimeMillis(), 10, null);
        return journal.pool().readSnapshot(s -> CompositePoolQuoter.load(s, catalog, ledger.currencies(), query));
    }

    @Test void catalogAndPriceAdjustmentUseMinorUnitsAndRejectUnknownInputs() {
        var codec = ShopCatalog.codec(ledger.currencies());
        var catalog = codec.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/products.yml")));
        var location = new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE);
        var ctx = ShopMarket.context(permission -> true, location);
        var preview = new PreTradeEvent(order(Side.BUY).quote());
        assertThrows(IllegalArgumentException.class, () -> preview.multiplyBps(0));
        preview.multiplyBps(12000);
        var stone = price(catalog, "stone", Side.BUY, 3);
        var quote = stone.price(stone.select(ctx).plan(), preview.factorBps()).quote();
        assertEquals(360L, quote.amounts().get(coin));
        var mixed = catalog.products().get("amethyst");
        assertEquals(FundingMode.WALLET_ONLY, mixed.funding());
        assertEquals(FundingMode.ROUTED,
                price(catalog, "amethyst", Side.SELL, 1).select(ctx).quote().funding());
        assertThrows(IllegalArgumentException.class, () -> new MarketQuote(UUID.randomUUID(), player,
                "amethyst", Side.SELL, 1, FundingMode.WALLET_ONLY, Map.of(coin, 1L), catalog.epoch(), "direct"));
        assertTrue(ShopAudit.check(shop).issues().isEmpty());
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.system("escrow_auction"), coin, 100L, "unassigned");
        assertFalse(ShopAudit.check(shop).issues().isEmpty());
    }

    @Test void inFlightExceptionFreezesBothRowsAndReviewCanOnlyRunOnce() {
        var order = order(Side.SELL);
        assertThrows(CompletionException.class, () -> shop.trade(order, null, () ->
                CompletableFuture.failedFuture(new IllegalStateException("inventory write interrupted"))).join());
        var frozen = journal.load(order.quote().operation());
        assertEquals(Phase.FROZEN, frozen.phase());
        UUID ticket = frozen.ids().withdrawal();
        assertEquals(State.FROZEN, journal.items().findById(ticket).join().state());
        assertTrue(journal.review(ticket, true, "moderator").applied());
        assertFalse(journal.review(ticket, true, "moderator").applied());
        restart();
        assertEquals(Phase.ROLLED_BACK, journal.load(frozen.op()).phase());
        assertEquals(1, journal.items().readyForOwner(player).join().size());
    }

    @Test void partialFillsHaveIndependentReceiptsAndCannotBorrowFromAnotherOrder() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), seller = UUID.randomUUID();
        var escrow = new EscrowJournal(shop);
        assertTrue(escrow.post(new Entry.Fund(UUID.randomUUID(), escrowOrder(a, 0), player, 300)).join().committed());
        assertTrue(escrow.post(new Entry.Fund(UUID.randomUUID(), escrowOrder(b, 0), player, 400)).join().committed());
        var first = escrow.post(new Entry.Fill(UUID.randomUUID(), escrowOrder(a, 1), seller, 120, 0)).join();
        var secondRequest = new Entry.Fill(UUID.randomUUID(), escrowOrder(a, 2), seller, 100, 0);
        var second = escrow.post(secondRequest).join();
        assertNotEquals(first.ledgerTx(), second.ledgerTx());
        assertEquals(second, escrow.post(secondRequest).join());
        var conflict = new Entry.Fill(secondRequest.operation(), secondRequest.order(), seller, 99, 0);
        assertThrows(CompletionException.class, () -> escrow.post(conflict).join());
        assertThrows(CompletionException.class, () -> escrow.post(new Entry.Fill(UUID.randomUUID(), escrowOrder(a, 3), seller, 81, 0)).join());
        assertThrows(CompletionException.class, () -> escrow.post(new Entry.Cancel(UUID.randomUUID(), escrowOrder(a, 3), seller, 80)).join());
        assertTrue(escrow.post(new Entry.Cancel(UUID.randomUUID(), escrowOrder(a, 3), player, 80)).join().committed());
        restart();
        var next = new EscrowJournal(shop);
        assertTrue(next.recover().join().issues().isEmpty());
        assertEquals(second, next.post(secondRequest).join());
        assertEquals(380, ledger.balanceMinor(wallet, coin));
        assertEquals(1220, ledger.balanceMinor(AccountId.player(seller), coin));
        assertEquals(400, ledger.balanceMinor(AccountId.system(Account.BUY_ORDER.key()), coin));
        assertTrue(ShopAudit.report(shop, 1, next.audit()).stream().anyMatch(line -> line.values().contains(b.toString())));
    }

    @Test void escrowRestartAndDiscrepancyIsolation() {
        UUID order = UUID.randomUUID();
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER fail_escrow BEFORE UPDATE ON shop_escrow_journal
                BEGIN SELECT RAISE(ABORT,'commit lost'); END
                """));
        var funding = new Entry.Fund(UUID.randomUUID(), escrowOrder(order, 0), player, 110);
        assertThrows(CompletionException.class, () -> new EscrowJournal(shop).post(funding).join());
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER fail_escrow"));
        restart();
        var next = new EscrowJournal(shop);
        assertTrue(next.recover().join().issues().isEmpty());
        assertTrue(next.available(Account.BUY_ORDER));
        var receipt = next.post(funding).join();
        assertTrue(receipt.committed());
        assertEquals(890, ledger.balanceMinor(wallet, coin));
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.system(Account.BUY_ORDER.key()), coin, 1, "drift");
        assertTrue(next.recover().join().blocked().contains(Account.BUY_ORDER));
        assertEquals(receipt, next.post(funding).join());
        assertThrows(CompletionException.class, () -> next.post(new Entry.Cancel(UUID.randomUUID(), escrowOrder(order, 1), player, 110)).join());
        assertEquals(Phase.SETTLED, shop.trade(order(Side.BUY), null, () -> CompletableFuture.completedFuture(true)).join().phase());
    }

    private ShopEscrow.Order escrowOrder(UUID order, long sequence) {
        return new ShopEscrow.Order(Account.BUY_ORDER, order, sequence, coin);
    }

    @Test void twoProductsCompeteForLastUnitAndRecoveryDoesNotConsultNewPrices() {
        var first = order(Side.BUY);
        var other = new MarketQuote(UUID.randomUUID(), player, "other", Side.BUY, 1, FundingMode.ROUTED,
                Map.of(coin, 170L), UUID.randomUUID(), "direct");
        var second = new Order(other, null, first.resources(), "other snapshot", null, List.of(), TxChannel.SHOP);
        var one = shop.trade(first, null, () -> CompletableFuture.completedFuture(true));
        var two = shop.trade(second, null, () -> CompletableFuture.completedFuture(true));
        CompletableFuture.allOf(one, two).handle((v, error) -> null).join();
        assertNotEquals(one.isCompletedExceptionally(), two.isCompletedExceptionally());
        restart();
        assertEquals(one.isCompletedExceptionally() ? 830L : 880L, ledger.balanceMinor(wallet, coin));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
    }

    @Test void reservedCapacityCoversUnclaimedRefundAndBlocksOverflowBeforeWithdrawal() {
        var full = new Order(order(Side.SELL).quote(), null, allocation("full", Long.MAX_VALUE), "item", null, List.of(), TxChannel.SHOP);
        assertThrows(CompletionException.class, () -> shop.trade(full, null, () -> CompletableFuture.completedFuture(true)).join());
        var buy = new Order(order(Side.BUY).quote(), null, allocation("full", Long.MAX_VALUE), "item", null, List.of(), TxChannel.SHOP);
        var paid = shop.trade(buy, null, () -> CompletableFuture.completedFuture(true)).join();
        var sale = new Order(order(Side.SELL).quote(), null, allocation("full", 0), "item", null, List.of(), TxChannel.SHOP);
        assertThrows(CompletionException.class, () -> shop.trade(sale, null, () -> fail()).join());
        restart();
        assertEquals(Phase.ROLLED_BACK, shop.refund(paid.op(), "admin").join().phase());
        assertEquals(Long.MAX_VALUE, allocation("full", 0).moves().getFirst().stock().available());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
    }

    @Test void aSharedContractCountsOnlyCommittedStockAndKeepsPeriodsIsolated() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.loadResource(getClass(), "/products.yml"));
        var ctx = ShopMarket.context(k -> true, new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE));
        var sell = price(catalog, "iron", Side.SELL, 10).select(ctx);
        var limit = sell.resources().limits().getLast();
        assertEquals(8192, limit.maximum());
        var key = limit.observed().key();
        var op = journal.begin(new Order(sell.quote(), null, sell.resources(), "stack", null, List.of(), TxChannel.SHOP), null);
        assertEquals(10, journal.pool().read(s -> MarketResources.usage(s, key)).count());
        assertEquals(0L, (long) journal.pool().read(s -> MarketResources.filled(s, key)));
        var second = new MarketQuote(UUID.randomUUID(), UUID.randomUUID(), "iron", Side.SELL, 1, FundingMode.ROUTED,
                Map.of(coin, 1L), catalog.epoch(), "alternate");
        var other = new MarketResources(allocation("other", 9).moves(), List.of(), List.of(limit), Long.MAX_VALUE);
        assertThrows(StaleOffer.class, () -> journal.begin(new Order(second, null, other, "stack", null, List.of(), TxChannel.SHOP), null));
        assertEquals(0L, allocation("other", 9).moves().getFirst().stock().held());
        journal.taken(op, false);
        var next = price(catalog, "iron", Side.SELL, 3).select(ctx);
        var sold = shop.trade(new Order(next.quote(), null, next.resources(), "stack", null, List.of(), TxChannel.SHOP), null, () ->
                CompletableFuture.completedFuture(true)).join();
        assertEquals(Phase.SETTLED, sold.phase());
        restart();
        assertEquals(3L, (long) journal.pool().read(s -> MarketResources.filled(s, key)));
        assertEquals(0L, (long) journal.pool().read(s -> MarketResources.filled(s, key + "/next")));
        assertEquals("3", journal.index().volume(catalog, "iron", false));
        assertThrows(StaleOffer.class, () -> new MarketResources.Limit(new MarketResources.Usage(key, 8191, 0),
                null, 8192, 0).check(2));
    }

    @Test void costOnlyPoolsAndOppositeCountersInvalidateOffersAndRefundDoesNotRewriteHistory() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.loadResource(getClass(), "/products.yml"));
        var ctx = ShopMarket.context(k -> true, new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE));
        var snapshot = price(catalog, "stone", Side.BUY, 1).select(ctx);
        var before = snapshot.resources().moves().getFirst().stock();
        var references = new MarketResources(allocation("other", 1).moves(), List.of(before), List.of(), Long.MAX_VALUE);
        var pending = new Order(order(Side.BUY).quote(), null, references, "other", null, List.of(), TxChannel.SHOP);
        var paid = shop.trade(new Order(snapshot.quote(), null, snapshot.resources(), "stone", null, List.of(), TxChannel.SHOP), null, () -> CompletableFuture.completedFuture(true)).join();
        assertThrows(StaleOffer.class, () -> journal.begin(pending, null));
        var opposite = new MarketResources.Limit(new MarketResources.Usage("sale", 0, 0),
                snapshot.resources().limits().getFirst().observed(), 2, 0);
        var stale = new MarketResources(references.moves(), List.of(), List.of(opposite), Long.MAX_VALUE);
        assertThrows(StaleOffer.class, () -> journal.begin(new Order(pending.quote(), null, stale, "stale", null, List.of(), TxChannel.SHOP), null));
        shop.refund(paid.op(), "admin").join();
        assertEquals("1", journal.index().volume(catalog, "stone", true));
        restart();
        assertEquals("1", journal.index().volume(catalog, "stone", true));
        assertEquals(0, allocation("other", 1).moves().getFirst().stock().held());
    }

    @Test void quantitiesAndGrossStayInOriginalWindowAcrossRefund() {
        var limit = new MarketResources.Limit(new MarketResources.Usage("old", 0, 0), new MarketResources.Usage("other", 0, 0), 1, 120);
        var offer = new Order(order(Side.BUY).quote(), null,
                new MarketResources(allocation("a", 1).moves(), List.of(), List.of(limit), Long.MAX_VALUE), "item", null, List.of(), TxChannel.SHOP);
        var paid = shop.trade(offer, null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(120L, journal.pool().read(s -> MarketResources.usage(s, "old")).gross());
        var second = new Order(order(Side.BUY).quote(), null,
                new MarketResources(allocation("b", 1).moves(), List.of(), List.of(limit), Long.MAX_VALUE), "item", null, List.of(), TxChannel.SHOP);
        assertThrows(CompletionException.class, () -> shop.trade(second, null, () -> CompletableFuture.completedFuture(true)).join());
        var next = new MarketResources.Limit(new MarketResources.Usage("new", 0, 0), new MarketResources.Usage("other", 0, 0), 1, 120);
        var valid = new Order(second.quote(), null, new MarketResources(second.resources().moves(), List.of(), List.of(next), Long.MAX_VALUE),
                "item", null, List.of(), TxChannel.SHOP);
        assertEquals(Phase.SETTLED, shop.trade(valid, null, () -> CompletableFuture.completedFuture(true)).join().phase());
        restart();
        shop.refund(paid.op(), "admin").join();
        assertEquals(0L, journal.pool().read(s -> MarketResources.usage(s, "old")).count());
        assertEquals(1L, journal.pool().read(s -> MarketResources.usage(s, "new")).count());
    }

    @Test void mixedPoolsRejectStalePricesWithoutLeakingEarlierReservations() {
        var first = allocation("a", 3).moves().getFirst();
        var second = allocation("b", 1).moves().getFirst();
        var two = new MarketResources(List.of(first, second), List.of(), List.of(), Long.MAX_VALUE);
        var offer = new Order(order(Side.BUY).quote(), null, two, "both", null, List.of(), TxChannel.SHOP);
        var single = new Order(order(Side.BUY).quote(), null, allocation("b", 1), "one", null, List.of(), TxChannel.SHOP);
        shop.trade(single, null, () -> CompletableFuture.completedFuture(true)).join();
        assertThrows(CompletionException.class, () -> shop.trade(offer, null, () -> CompletableFuture.completedFuture(true)).join());
        assertEquals(first, allocation("a", 3).moves().getFirst());
        assertEquals(880, ledger.balanceMinor(wallet, coin));
        assertTrue(ShopAccess.canTrade(org.bukkit.GameMode.SURVIVAL, false, false, false));
        assertFalse(ShopAccess.canTrade(org.bukkit.GameMode.CREATIVE, false, false, false));
        assertTrue(ShopAccess.canTrade(org.bukkit.GameMode.CREATIVE, false, true, true));
        assertFalse(ShopAccess.canTrade(org.bukkit.GameMode.SPECTATOR, true, true, true));
        assertEquals(TradePrice.MIN_FACTOR_BPS, ShopAccess.MIN_FACTOR_BPS);
        assertEquals(TradePrice.MAX_FACTOR_BPS, ShopAccess.MAX_FACTOR_BPS);
    }

    private static final String ROUTES = """
            a:
              item: STONE
              pool: first
              initial-stock: 30
              funding: ROUTED
              buy: {coins: 90}
              sell: {coins: 30}
              when: perm(shop.a)
              tax-ppm: 0
            b:
              item: COBBLESTONE
              pool: second
              initial-stock: 30
              funding: ROUTED
              buy: {coins: 60}
              sell: {coins: 50}
              when: perm(shop.b)
              tax-ppm: 0
            slab:
              item: STONE_SLAB
              funding: ROUTED
              tax-ppm: 0
              recipes:
                - id: cut
                  yield: 2
                  safe-sell: true
                  inputs: [{any-of: [a, b], count: 1}]
            bundle:
              item: PISTON
              funding: ROUTED
              tax-ppm: 0
              recipes:
                - id: combine
                  yield: 1
                  safe-sell: false
                  inputs: [{any-of: [a], count: 2}, {any-of: [b], count: 3}]
            """;

    @Test void routeComparisonRequiresIdenticalCurrenciesAndNoWorseComponent() {
        var context = ShopMarket.context(k -> true,
                new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE));
        var codec = ShopCatalog.codec(ledger.currencies());
        var different = codec.decodeOrThrow(YamlLoader.parseString(ROUTES.replace("buy: {coins: 60}", "buy: {stardust: 1}")));
        assertEquals(different.plans().get("slab").getFirst(), price(different, "slab", Side.BUY, 2).select(context).plan());

        var mixed = ROUTES.replace("buy: {coins: 90}", "buy: {coins: 90, stardust: 2}")
                .replace("buy: {coins: 60}", "buy: {coins: 60, stardust: 3}");
        var tradeOff = codec.decodeOrThrow(YamlLoader.parseString(mixed));
        assertEquals(tradeOff.plans().get("slab").getFirst(), price(tradeOff, "slab", Side.BUY, 2).select(context).plan());
        var cheaper = codec.decodeOrThrow(YamlLoader.parseString(mixed.replace("stardust: 3", "stardust: 2")));
        assertEquals(Map.of(coin, 60L, dust, 2L), price(cheaper, "slab", Side.BUY, 2).select(context).quote().amounts());
    }

    @Test void equalQuantityUsesTheAffordableRouteAndNeverSplitsBelowTheRecipeBatch() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.parseString(
                ROUTES.replace("sell: {coins: 30}", "sell: {coins: 80}")));
        var context = ShopMarket.context(k -> true,
                new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE));
        var sale = price(catalog, "slab", Side.SELL, 6);
        assertNull(sale.matchQuantity(context, 1));
        var part = sale.matchQuantity(context, 3);
        assertEquals(2, part.query().count());
        assertEquals(50, part.select(context).quote().amounts().get(coin));
        assertEquals(150, sale.select(context).quote().amounts().get(coin));
        assertThrows(IllegalArgumentException.class, () -> ShopCatalog.codec(ledger.currencies()).decodeOrThrow(
                YamlLoader.parseString(ROUTES.replace("sell: {coins: 30}", "sell: {coins: 90, stardust: 1}"))));
    }

    @Test void virtualInventoryPersistsAcrossRestartWithoutGeneratingPhysicalStock() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.parseString("""
                ore:
                  item: IRON_INGOT
                  pool: test_decay
                  initial-stock: 20
                  funding: ROUTED
                  buy: {coins: 10}
                  sell: {coins: 5}
                  tax-ppm: 0
                  curve: {type: HYPERBOLIC, median: 30, min: 0.5, max: 3, shortage-half-life-ms: 1000, surplus-half-life-ms: 2000}
                """));
        var ctx = com.aether.core.execution.ExecutionContext.create();
        var first = price(catalog, "ore", Side.BUY, 2).select(ctx);
        var order = new Order(first.quote(), null, first.resources(), "ore", null, List.of(), TxChannel.SHOP);
        var paid = shop.trade(order, null, () -> CompletableFuture.completedFuture(true)).join();
        restart();
        var stock = price(catalog, "ore", Side.BUY, 1).snapshot().stocks().get("test_decay");
        var atom = catalog.products().get("ore").source();
        assertEquals(18, stock.available());
        assertEquals(6, stock.pricingOffset(atom, stock.sampled() + 1000), 1e-8);
        assertEquals(0, stock.pricingOffset(atom, stock.sampled() - 1000));
        shop.refund(paid.op(), "admin").join();
        assertEquals(20, price(catalog, "ore", Side.BUY, 1).snapshot().stocks().get("test_decay").available());
    }

    @Test void dnfFiltersBeforePricingAndRechecksOnlyTheBoundRoute() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.parseString(ROUTES));
        var source = price(catalog, "slab", Side.BUY, 2);
        var location = new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE);
        var no = ShopMarket.context(key -> false, location);
        var a = ShopMarket.context("shop.a"::equals, location);
        var b = ShopMarket.context("shop.b"::equals, location);
        var both = ShopMarket.context(key -> true, location);
        assertThrows(StaleOffer.class, () -> source.select(no));
        assertThrows(StaleOffer.class, () -> price(catalog, "slab", Side.BUY, 1).select(both));
        var sale = price(catalog, "slab", Side.SELL, 1);
        assertTrue(sale.amounts(no, 64).isEmpty());
        assertArrayEquals(new int[]{2, 4, 6}, sale.amounts(a, 7).stream().toArray());
        assertEquals(62, sale.maximumSale(a, 63).select(a).quote().quantity());
        assertThrows(StaleOffer.class, () -> sale.maximumSale(no, 64));
        assertThrows(StaleOffer.class, () -> sale.maximumSale(a, 1));
        assertEquals(90, source.select(a).quote().amounts().get(coin));
        assertEquals(60, source.select(b).quote().amounts().get(coin));
        assertEquals(source.select(b).quote(), source.select(both).quote());
        assertFalse(source.select(both).plan().allows(a, true, 2));
        assertEquals(50, price(catalog, "slab", Side.SELL, 2).select(both).quote().amounts().get(coin));
        assertThrows(StaleOffer.class, () -> price(catalog, "bundle", Side.SELL, 1).select(both));
        assertThrows(StaleOffer.class, () -> price(catalog, "bundle", Side.BUY, 1).select(a));
        var bundle = price(catalog, "bundle", Side.BUY, 1).select(both);
        var paid = shop.trade(new Order(bundle.quote(), null, bundle.resources(), "item", null, List.of(), TxChannel.SHOP), null, () -> CompletableFuture.completedFuture(true)).join();
        var cost = ShopAudit.detail(journal, paid.op()).stream().filter(line -> line.key().equals("audit-cost")).findFirst().orElseThrow();
        assertEquals(java.util.Set.of("first × 2", "second × 3"), java.util.Set.copyOf((List<?>) cost.values().get(1)));
        assertEquals(640, ledger.balanceMinor(wallet, coin));
        assertEquals(28, allocation("first", 0).moves().getFirst().stock().available());
        assertEquals(27, allocation("second", 0).moves().getFirst().stock().available());
        restart();
        shop.refund(paid.op(), "admin").join();
        assertEquals(30, allocation("first", 0).moves().getFirst().stock().available());
        assertEquals(30, allocation("second", 0).moves().getFirst().stock().available());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
    }

    @Test void realDynamicTransactionsAffectNextPriceAndRespectTierSnapshot() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.loadResource(getClass(), "/products.yml"));
        var ctx = ShopMarket.context(k -> true, new AetherShopPlugin.Location(UUID.randomUUID(), null, AetherShopPlugin.NotApplicable.INSTANCE));
        var start = price(catalog, "iron", Side.SELL, 64).select(ctx);
        var first = new Order(start.quote(), null, start.resources(), "stack", null, List.of(), TxChannel.SHOP);
        shop.trade(first, null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(1000L + start.quote().amounts().get(coin), ledger.balanceMinor(wallet, coin));
        var second = price(catalog, "iron", Side.SELL, 64).select(ctx);
        assertTrue(second.quote().amounts().get(coin) < start.quote().amounts().get(coin));
        assertTrue(second.quote().amounts().get(dust) > 0);
        var next = new Order(second.quote(), null, second.resources(), "stack", null, List.of(), TxChannel.SHOP);
        shop.trade(next, null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(1000L + second.quote().amounts().get(dust), ledger.balanceMinor(wallet, dust));
        assertEquals(2176L, allocation("iron", 0).moves().getFirst().stock().available());
    }

    @Test void stageRequiresResolvedProgressEvenAtStageZero() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(
                YamlLoader.parseString(ROUTES.replace("when: perm(shop.a)", "min-stage: 0")));
        var q = price(catalog, "a", Side.SELL, 1);
        var world = UUID.randomUUID();
        assertThrows(StaleOffer.class, () -> q.select(ShopMarket.context(k -> true,
                new AetherShopPlugin.Location(world, null, AetherShopPlugin.NotApplicable.INSTANCE))));
        assertThrows(StaleOffer.class, () -> q.select(ShopMarket.context(k -> true,
                new AetherShopPlugin.Location(world, UUID.randomUUID(), new AetherShopPlugin.NotReady("loading")))));
        assertNotNull(q.select(ShopMarket.context(k -> true, new AetherShopPlugin.Location(world, UUID.randomUUID(), new AetherShopPlugin.Resolved(0)))));
        var formula = "curve: {type: FORMULA, median: 10, min: 0.5, max: 2, expression: 'base + phase'}";
        var gates = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(
                YamlLoader.parseString(ROUTES.replace("when: perm(shop.a)", formula)));
        var unresolved = ShopMarket.context(k -> true, new AetherShopPlugin.Location(world, null, AetherShopPlugin.NotApplicable.INSTANCE));
        assertEquals(60, price(gates, "slab", Side.BUY, 2).select(unresolved).quote().amounts().get(coin));
        assertThrows(StaleOffer.class, () -> price(gates, "a", Side.SELL, 1).select(unresolved));
    }

    @Test void basketHandoffPrecedesDrainAndRestartReturnsOnlyUnadoptedStacks() {
        var first = order(Side.SELL);
        var basket = new BasketSettlement(shop, player);
        var stacks = List.of(new BasketSettlement.StagedItem(first.quote().operation(), first.bundlePayload()),
                new BasketSettlement.StagedItem(UUID.randomUUID(), "1:remaining"));
        assertTrue(basket.acquirePartial(stacks, () -> CompletableFuture.completedFuture(new java.util.BitSet())).join().isEmpty());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        var all = new java.util.BitSet(2);
        all.set(0, 2);
        var held = basket.acquirePartial(stacks, () -> CompletableFuture.completedFuture(all)).join();
        assertEquals(2, held.size());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertThrows(CompletionException.class, () -> basket.sell(held.getLast(), first, () -> CompletableFuture.completedFuture(true)).join());
        assertEquals(Phase.SETTLED, basket.sell(held.getFirst(), first, () -> CompletableFuture.completedFuture(true)).join().phase());
        assertFalse(basket.release(held.getFirst()).join());
        restart();
        restart();
        assertEquals(1120L, ledger.balanceMinor(wallet, coin));
        var ready = journal.items().readyForOwner(player).join();
        assertEquals(1, ready.size());
        assertEquals("1:remaining", ready.getFirst().payload());
    }

    @Test void basketCannotDrainBeforeTicketsOrReturnAmbiguousInventory() {
        var basket = new BasketSettlement(shop, player);
        var stack = new BasketSettlement.StagedItem(UUID.randomUUID(), "1:ambiguous");
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER bad_take BEFORE INSERT ON shop_items BEGIN SELECT RAISE(ABORT,'failed'); END
                """));
        var calls = new AtomicInteger();
        assertThrows(CompletionException.class, () -> basket.acquireOne(stack, () ->
                CompletableFuture.completedFuture(calls.incrementAndGet() == 1)).join());
        assertEquals(0, calls.get());
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER bad_take"));
        assertThrows(CompletionException.class, () -> basket.acquireOne(stack, () ->
                CompletableFuture.failedFuture(new IllegalStateException("drain interrupted"))).join());
        restart();
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertEquals(State.FROZEN, journal.items().page(1).join().getFirst().state());
    }

    @Test void pluginBytecodeUsesOnlyPlatformBoundaries() {
        var guard = BytecodeArchGuard.scanMainClassesOf(AetherShopPlugin.class);
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoPublicListener();
        guard.assertNoPackageCycles("com.aether.shop.app");
        guard.assertNoDependencyOn(List.of("net.minecraft.", "org.bukkit.craftbukkit.", "java.sql.", "io.netty."));
    }
}

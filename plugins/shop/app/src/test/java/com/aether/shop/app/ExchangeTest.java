package com.aether.shop.app;

import com.aether.gameplay.economy.AccountId;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.TradeBoard;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.api.TradeBoard.Terms;
import com.aether.shop.api.TradeBoard.Position;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

final class ExchangeTest extends ShopFixture {
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();

    private MarketOrders board(Account type) {
        TradeBoard rules = type == Account.AUCTION ? new TradeBoard.Auction() {
            @Override public void validate(Terms terms) {}
            @Override public long minimumBid(Listing row) {
                return row.position().reserved() == 0 ? row.terms().price() : row.position().reserved() + 1;
            }
            @Override public long listingFee(Terms terms) { return 0L; }
            @Override public long antiSnipeSeconds() { return 0L; }
            @Override public Bid bid(Listing row, long value, long now) {
                return new Bid(value, value == 400, row.position().expires());
            }
        } : new TradeBoard.BuyOrder() {
            @Override public void validate(Terms terms) {}
            @Override public boolean prefer(Listing row, int count, long alternative) {
                return Math.multiplyExact(row.terms().price(), count) > alternative;
            }
        };
        return new MarketOrders(rules, new OrderJournal(journal.pool(), journal.items()), new EscrowJournal(shop),
                shop.resources(), () -> 1);
    }

    private Listing fresh(Account type) {
        var t = new Terms("stone", "stone", coin, 100, type == Account.AUCTION ? 400 : 0, 6, 50000);
        return new Listing(UUID.randomUUID(), type, player, t, new Position(0, System.currentTimeMillis() + 60000, 6, 0, null));
    }

    private BasketSettlement.Held held(UUID owner, String payload) {
        return Objects.requireNonNull(new BasketSettlement(shop, owner).acquireOne(
                new BasketSettlement.StagedItem(UUID.randomUUID(), payload),
                () -> CompletableFuture.completedFuture(true)).join());
    }

    private long money(UUID customer) { return ledger.balanceMinor(AccountId.player(customer), coin); }

    @Test void remountDrainsTheRetiredGenerationAndNeverAdmitsOldDialogs() {
        var slot = new MarketSlot();
        var original = board(Account.AUCTION);
        var firstMount = slot.mount((start, scope) -> start.thenApply(v -> original));
        assertSame(original, slot.current());
        assertThrows(IllegalStateException.class, () -> slot.mount((v, scope) -> fail()));
        var slow = new CompletableFuture<Boolean>();
        var accepted = slot.submit(original, () -> slow);
        firstMount.close();
        assertNull(slot.current());
        var replacement = board(Account.AUCTION);
        var nextMount = slot.mount((start, scope) -> start.thenApply(v -> replacement));
        assertNull(slot.current());
        slow.complete(true);
        assertTrue(accepted.join());
        firstMount.close();
        assertSame(replacement, slot.current());
        assertThrows(CompletionException.class, () -> slot.submit(original, () -> fail()).join());
        nextMount.close();
        assertThrows(IllegalStateException.class, () -> slot.mount((v, scope) -> { throw new IllegalStateException("attach"); }));
        slot.mount((v, scope) -> CompletableFuture.failedFuture(new IllegalStateException("migration")));
        assertNull(slot.current());
        slot.mount((v, scope) -> CompletableFuture.completedFuture(replacement)).close();
    }

    @Test void pendingRowsStayHiddenAndRejectedExpiryDoesNotStarveOtherOrders() {
        var board = board(Account.AUCTION);
        var lot = fresh(Account.AUCTION);
        assertTrue(board.create(UUID.randomUUID(), lot, held(player, "6:stone")).join());
        assertEquals(lot.id(), board.book().page(Account.AUCTION, player, new ShopSearch.Query("ton", java.util.List.of()), 0, 10).join().rows().getFirst().id());
        assertTrue(board.book().page(Account.AUCTION, null, new ShopSearch.Query("%", java.util.List.of()), 0, 10).join().rows().isEmpty());
        assertTrue(board.book().page(Account.AUCTION, first, new ShopSearch.Query("stone", java.util.List.of()), 0, 10).join().rows().isEmpty());
        journal.pool().writeTransactionVoid(s -> s.execute("UPDATE shop_orders SET pending='busy'"));
        assertTrue(board.book().page(Account.AUCTION, null, ShopSearch.Query.ALL, 0, 10).join().rows().isEmpty());
        journal.pool().writeTransactionVoid(s -> s.execute("UPDATE shop_orders SET pending=NULL,expires=1"));
        assertEquals(1, board.book().expired(Account.AUCTION).join().size());
        board.book().defer(lot, 15).join();
        assertTrue(board.book().expired(Account.AUCTION).join().isEmpty());
        var expired = board.book().get(Account.AUCTION, lot.id()).join();
        assertTrue(board.close(UUID.randomUUID(), expired, null, false).join());
        assertEquals("6:stone", journal.items().readyForOwner(player).join().getFirst().payload());
        assertTrue(board.escrow().audit().issues().isEmpty());
    }

    @Test void stagedSplitConsumesOnlyTheMatchedPartAndChargesPersonalQuotaOnce() {
        var board = board(Account.BUY_ORDER);
        var order = fresh(Account.BUY_ORDER);
        assertTrue(board.create(UUID.randomUUID(), order, null).join());
        var listing = board.book().best(first, "stone", coin).join();
        var basket = new BasketSettlement(shop, first);
        var original = held(first, "7:stone");
        var id = original.stack().operation();
        var parts = basket.split(original, new BasketSettlement.StagedItem(id, "6:stone"),
                new BasketSettlement.StagedItem(UUID.randomUUID(), "1:stone")).join();
        assertFalse(basket.release(original).join());
        var policy = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(com.aether.core.config.YamlLoader.parseString("""
                stone:
                  item: STONE
                  pool: base
                  initial-stock: 20
                  funding: ROUTED
                  buy: {coins: 120}
                  sell: {coins: 90}
                  tax-ppm: 0
                  limits:
                    window: {period: daily, zone: UTC}
                    sell: 6
                """));
        var query = new CompositePoolQuoter.Query(id, first, "stone", com.aether.shop.api.MarketQuote.Side.SELL,
                6, System.currentTimeMillis(), 1, null);
        var server = journal.pool().read(s -> CompositePoolQuoter.load(s, policy, ledger.currencies(), query))
                .select(com.aether.core.execution.ExecutionContext.create());
        var compare = new ShopIntent.Order(server.quote(), null, server.resources(), "stone", null,
                List.of(), com.aether.gameplay.economy.TxChannel.SHOP);
        assertTrue(board.fill(id, listing, first, 6, parts.getFirst(), compare).join());
        assertTrue(board.fill(id, listing, first, 6, parts.getFirst(), compare).join());
        var key = server.resources().limits().getFirst().observed().key();
        assertEquals(6, journal.pool().read(s -> MarketResources.usage(s, key)).count());
        assertEquals(20, journal.pool().read(s -> MarketResources.read(s, "base", 20)).available());
        assertNull(board.book().best(first, "stone", coin).join());
        restart();
        assertEquals("6:stone", journal.items().readyForOwner(player).join().getFirst().payload());
        assertEquals("1:stone", journal.items().readyForOwner(first).join().getFirst().payload());
        assertEquals(1570, money(first));
    }

    @Test void invalidPersistedCurrencyIsIsolatedToTheMountedBoard() {
        var board = board(Account.BUY_ORDER);
        var order = fresh(Account.BUY_ORDER);
        board.create(UUID.randomUUID(), order, null).join();
        OrderJournal.validate(journal.pool(), board.rules(), ledger.currencies()).join();
        journal.pool().writeTransactionVoid(s -> s.execute("UPDATE shop_orders SET coin='missing'"));
        assertThrows(CompletionException.class,
                () -> OrderJournal.validate(journal.pool(), board.rules(), ledger.currencies()).join());
        OrderJournal.validate(journal.pool(), board(Account.AUCTION).rules(), ledger.currencies()).join();
        assertEquals(java.util.Set.of(Account.BUY_ORDER), ShopAudit.check(shop).blocked());
        assertEquals(400, money(player));
    }

    @Test void twoFillsRetryAndCancelOnlyTheRemainingBalance() {
        var board = board(Account.BUY_ORDER);
        var order = fresh(Account.BUY_ORDER);
        assertTrue(board.create(UUID.randomUUID(), order, null).join());
        assertThrows(CompletionException.class, () -> board.create(UUID.randomUUID(), fresh(Account.BUY_ORDER), null).join());
        var current = board.book().get(Account.BUY_ORDER, order.id()).join();
        assertTrue(board.fill(UUID.randomUUID(), current, first, 2, held(first, "2:stone"), null).join());
        var changed = board.book().best(second, "stone", coin).join();
        assertNotNull(changed);
        assertEquals(4, changed.position().remaining());
        assertThrows(CompletionException.class, () -> board.close(UUID.randomUUID(), current, player, false).join());
        var id = UUID.randomUUID();
        var stack = held(second, "3:stone");
        assertTrue(board.fill(id, changed, second, 3, stack, null).join());
        assertTrue(board.fill(id, changed, second, 3, stack, null).join());
        var last = board.book().get(Account.BUY_ORDER, order.id()).join();
        assertTrue(board.close(UUID.randomUUID(), last, player, false).join());
        assertEquals(500, money(player));
        assertEquals(1190, money(first));
        assertEquals(1285, money(second));
        assertEquals(2, journal.items().readyForOwner(player).join().size());
        assertTrue(board.escrow().audit().issues().isEmpty());
    }

    @Test void atomicOutbidAndBuyoutThenRecoveryReleasesOnlyOneDelivery() {
        var board = board(Account.AUCTION);
        var lot = fresh(Account.AUCTION);
        assertTrue(board.create(UUID.randomUUID(), lot, held(player, "6:stone")).join());
        assertTrue(board.bid(UUID.randomUUID(), lot, first, 150).join());
        var previous = board.book().get(Account.AUCTION, lot.id()).join();
        assertEquals(850, money(first));
        assertFalse(board.bid(UUID.randomUUID(), previous, second, 1100).join());
        assertEquals(850, money(first));
        assertTrue(board.bid(UUID.randomUUID(), previous, second, 220).join());
        assertEquals(1000, money(first));
        assertEquals(780, money(second));
        var current = board.book().get(Account.AUCTION, lot.id()).join();
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER lost BEFORE UPDATE OF state ON shop_order_steps
                BEGIN SELECT RAISE(ABORT,'lost'); END
                """));
        assertThrows(CompletionException.class, () -> board.bid(UUID.randomUUID(), current, second, 400).join());
        assertTrue(journal.items().readyForOwner(second).join().isEmpty());
        assertTrue(board.escrow().audit().blocked().contains(Account.AUCTION));
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER lost"));
        restart();
        var recovered = new EscrowJournal(shop);
        assertTrue(recovered.recover().join().issues().isEmpty());
        assertTrue(recovered.recover().join().issues().isEmpty());
        assertEquals(600, money(second));
        assertEquals(1380, money(player));
        assertEquals(1, journal.items().readyForOwner(second).join().size());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
    }

    @Test void paidOrderCanBeReconciledInPlaceAndAuditedByBothIds() {
        var board = board(Account.BUY_ORDER);
        var listing = fresh(Account.BUY_ORDER);
        var op = UUID.randomUUID();
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER lost BEFORE UPDATE OF state ON shop_order_steps
                BEGIN SELECT RAISE(ABORT,'lost'); END
                """));
        assertThrows(CompletionException.class, () -> board.create(op, listing, null).join());
        assertFalse(board.escrow().available(Account.BUY_ORDER));
        assertTrue(board.escrow().available(Account.AUCTION));
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER lost"));
        assertTrue(board.escrow().reconcile(op).join());
        assertFalse(board.escrow().reconcile(op).join());
        assertTrue(board.escrow().audit().blocked().isEmpty());
        assertTrue(ShopAudit.detail(journal, listing.id()).stream().anyMatch(line -> line.values().contains(op.toString())));
        assertTrue(ShopAudit.detail(journal, op).getFirst().values().contains(listing.id().toString()));
        assertEquals(400, money(player));
    }

    @Test void failedAdminRefundLeavesListingAndFundsIntact() {
        var board = board(Account.AUCTION);
        var lot = fresh(Account.AUCTION);
        board.create(UUID.randomUUID(), lot, held(player, "6:stone")).join();
        board.bid(UUID.randomUUID(), lot, first, 100).join();
        var row = board.book().get(Account.AUCTION, lot.id()).join();
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.player(first), coin, 100000, "cap");
        assertFalse(board.close(UUID.randomUUID(), row, second, true).join());
        assertEquals(row, board.book().get(Account.AUCTION, lot.id()).join());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertTrue(board.escrow().audit().issues().isEmpty());
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.player(first), coin, 100, "clear");
        assertTrue(board.close(UUID.randomUUID(), row, second, true).join());
        assertEquals(200, money(first));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
    }

    @Test void unloadingBeforeDatabasePublicationReleasesExactlyThisSubscription() {
        var registry = new com.aether.core.db.SharedDatabaseRegistry();
        var slot = new MarketSlot();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var pending = new CompletableFuture<MarketOrders>();
        var registration = slot.mount((previous, scope) -> {
            scope.own(registry.attachAsync("shop", handle -> previous.thenRun(calls::incrementAndGet)));
            return pending;
        });
        registration.close();
        assertTrue(pending.isCancelled());
        try (var ignored = registry.publish("shop", new ShopDatabase(journal.pool()))) {
            assertEquals(0, calls.get());
            var next = board(Account.AUCTION);
            var ready = slot.mount((v, scope) -> CompletableFuture.completedFuture(next));
            registration.close();
            assertSame(next, slot.current());
            ready.close();
        }
    }

    @Test void auctionListingFeeChargesSystemTaxAndRejectsUnfundedListing() {
        TradeBoard feeRules = new TradeBoard.Auction() {
            @Override public void validate(Terms terms) {}
            @Override public long minimumBid(Listing row) {
                return row.position().reserved() == 0 ? row.terms().price() : row.position().reserved() + 1;
            }
            @Override public long listingFee(Terms terms) { return 25L; }
            @Override public long antiSnipeSeconds() { return 0L; }
            @Override public Bid bid(Listing row, long value, long now) {
                return new Bid(value, value >= 400, row.position().expires());
            }
        };
        var board = new MarketOrders(feeRules, new OrderJournal(journal.pool(), journal.items()),
                new EscrowJournal(shop), shop.resources(), () -> 5);
        var lot = fresh(Account.AUCTION);
        assertTrue(board.create(UUID.randomUUID(), lot, held(player, "6:stone")).join());
        assertEquals(975, money(player));
        assertEquals(25, ledger.balanceMinor(AccountId.SYSTEM_TAX, coin));
        var open = board.book().get(Account.AUCTION, lot.id()).join();
        assertEquals(0, open.position().version());
        assertTrue(board.bid(UUID.randomUUID(), open, first, 150).join());
        var afterBid = board.book().get(Account.AUCTION, lot.id()).join();
        assertTrue(board.bid(UUID.randomUUID(), afterBid, second, 400).join());
        assertEquals(1, journal.items().readyForOwner(second).join().size());
        assertTrue(board.escrow().audit().issues().isEmpty());
        var stuck = fresh(Account.AUCTION);
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER lost_fee BEFORE UPDATE ON shop_fee_journal
                BEGIN SELECT RAISE(ABORT,'lost fee'); END
                """));
        assertThrows(CompletionException.class, () -> board.create(UUID.randomUUID(), stuck, held(player, "6:stone")).join());
        assertTrue(board.escrow().audit().blocked().contains(Account.AUCTION));
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER lost_fee"));
        restart();
        var recovered = new EscrowJournal(shop);
        assertTrue(recovered.recover().join().issues().isEmpty());
        assertNotNull(new OrderJournal(journal.pool(), journal.items()).get(Account.AUCTION, stuck.id()).join());
        ledger.setBalance(UUID.randomUUID(), "test", player, wallet, coin, 10, "too low");
        var unfunded = fresh(Account.AUCTION);
        var live = new MarketOrders(feeRules, new OrderJournal(journal.pool(), journal.items()),
                recovered, shop.resources(), () -> 5);
        assertFalse(live.create(UUID.randomUUID(), unfunded, held(player, "6:stone")).join());
        assertEquals("6:stone", journal.items().readyForOwner(player).join().getFirst().payload());
    }
}

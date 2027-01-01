package com.aether.shop.app;

import com.aether.core.spatial.PackedPos;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.api.ShopStorage.Offer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

final class ContainerJournalTest extends ShopFixture {
    private final UUID box = UUID.randomUUID(), owner = UUID.randomUUID(), island = UUID.randomUUID();

    private static com.aether.engine.item.InventoryPlan plan(boolean buy, int amount) {
        return new com.aether.engine.item.InventoryPlan(java.util.List.of(
                new com.aether.engine.item.InventoryPlan.Slot(0, buy ? amount : 0, buy ? 0 : amount)));
    }

    @BeforeEach void register() {
        journal.pool().writeTransactionVoid(s -> {
            s.execute("""
                    CREATE TABLE shop_boxes(id TEXT PRIMARY KEY,owner TEXT,coin TEXT,buy INTEGER,sell INTEGER,
                      version INTEGER,state TEXT,island TEXT,stamp TEXT,paused INTEGER)
                    """);
            s.update("INSERT INTO shop_boxes VALUES (?,?,'coins',100,50,1,'ACTIVE',?,NULL,0)",
                    p -> p.setString(1, box.toString()).setString(2, owner.toString()).setString(3, island.toString()));
        });
    }

    private ContainerJournal containers() { return new ContainerJournal(journal, new EscrowJournal(shop), (_, _) -> {}); }
    private Offer request(boolean buying) { return new Offer(UUID.randomUUID(), box, 1, player, buying, "stack", box, 0, 0, 27, plan(buying, 2), 0); }

    @Test void rejectedFundingLeavesBothInventoriesAndMailboxUntouched() {
        var costly = new Offer(UUID.randomUUID(), box, 1, player, true, "stack", box, 0, 0, 27, plan(true, 11), 0);
        assertFalse(containers().trade(costly, () -> fail("unfunded withdrawal"), () -> fail()).join());
        assertTrue(journal.items().readyForOwner(owner).join().isEmpty());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
    }

    @Test void recordsPhysicalHalfAndLocalSlotsWithOneSuccessfulRetry() {
        var d = new Offer(UUID.randomUUID(), box, 1, player, true, "stack", box, 48, 33, 54,
                new com.aether.engine.item.InventoryPlan(java.util.List.of(
                        new com.aether.engine.item.InventoryPlan.Slot(28, 5, 3))), 0);
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.player(owner), coin, 100000, "cap");
        var desk = containers();
        assertThrows(CompletionException.class, () -> desk.trade(d, () -> completedFuture(true), () -> fail()).join());
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.player(owner), coin, 100, "room");
        var one = desk.retry(d.operation(), "first").handle((id, e) -> box.equals(id) ? 1 : 0);
        var two = desk.retry(d.operation(), "other").handle((id, e) -> box.equals(id) ? 1 : 0);
        assertEquals(1, one.join() + two.join());
        assertEquals(300, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
        var proof = journal.pool().read(s -> s.queryOne("""
                SELECT count(*) FROM shop_box_changes WHERE op=? AND part=33 AND slot=1 AND before_count=5 AND after_count=3
                """, p -> p.setString(1, d.operation().toString()), r -> r.getInt(1)));
        assertEquals(1, proof);
    }

    @Test void rejectedPayoutCanOnlyBeRetriedAfterAConfirmedRefusal() {
        var d = request(true);
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.player(owner), coin, 100000, "cap");
        assertThrows(CompletionException.class, () -> containers().trade(d, () -> completedFuture(true), () -> fail()).join());
        assertEquals(800, ledger.balanceMinor(wallet, coin));
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        ledger.setBalance(UUID.randomUUID(), "test", player, AccountId.player(owner), coin, 100, "room");
        restart();
        containers().recover().join();
        assertEquals(box, containers().retry(d.operation(), "test").join());
        assertThrows(CompletionException.class, () -> containers().retry(d.operation(), "test").join());
        assertEquals(300, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
        assertTrue(ShopAudit.check(shop).issues().isEmpty());
    }

    @Test void fullBoxRefundsOwnerAndRestoresStackBeforeNextTrade() {
        var desk = containers();
        assertFalse(desk.trade(request(false), () -> completedFuture(true), () -> completedFuture(false)).join());
        assertEquals(1000, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
        assertTrue(desk.trade(request(true), () -> completedFuture(true), () -> fail()).join());
        assertEquals(1200, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(800, ledger.balanceMinor(wallet, coin));
        restart();
        containers().recover().join();
        assertEquals(2, journal.items().readyForOwner(player).join().size());
        assertTrue(ShopAudit.check(shop).issues().isEmpty());
    }

    @Test void onlineBuyerClaimsTheCommittedTicketOnceAndFullInventoryKeepsThatTicket() {
        var tickets = new java.util.ArrayList<UUID>();
        var attempts = new java.util.ArrayList<CompletableFuture<Boolean>>();
        var desk = new ContainerJournal(journal, new EscrowJournal(shop), (buyer, ticket) -> {
            assertEquals(player, buyer);
            tickets.add(ticket);
            boolean room = tickets.size() == 1;
            attempts.add(shop.claim(buyer, ticket, payload -> {
                assertEquals("2:stack", payload);
                return completedFuture(room);
            }));
        });
        assertTrue(desk.trade(request(true), () -> completedFuture(true), () -> fail()).join());
        assertTrue(attempts.getFirst().join());
        assertFalse(shop.claim(player, tickets.getFirst(), ignored -> fail()).join());
        assertTrue(desk.trade(request(true), () -> completedFuture(true), () -> fail()).join());
        assertFalse(attempts.getLast().join());
        assertEquals(2, tickets.size());
        restart();
        containers().recover().join();
        assertEquals(State.DONE, journal.items().findById(tickets.getFirst()).join().state());
        var ready = journal.items().readyForOwner(player).join();
        assertEquals(1, ready.size());
        assertEquals(tickets.getLast(), ready.getFirst().id());
        assertTrue(shop.claim(player, tickets.getLast(), ignored -> completedFuture(true)).join());
        assertTrue(ShopAudit.check(shop).issues().isEmpty());
    }

    @Test void uncertainInsertSurvivesRestartAndAllowsExactlyOneDecisionWithoutAddon() {
        var failed = containers().trade(request(false), () -> completedFuture(true),
                () -> CompletableFuture.failedFuture(new IllegalStateException("crash after insertion")));
        assertThrows(CompletionException.class, failed::join);
        assertEquals(900, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
        restart();
        containers().recover().join();
        var id = journal.pool().read(s -> s.queryOne("SELECT op FROM shop_box_trades WHERE state='FROZEN_INSERT'",
                p -> {}, r -> UUID.fromString(r.getString(1))));
        assertNotNull(id);
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertEquals(box, containers().review(id, "reviewer", true).join());
        assertThrows(CompletionException.class, () -> containers().review(id, "other", false).join());
        assertEquals(1100, ledger.balanceMinor(wallet, coin));
        assertTrue(ShopAudit.check(shop).issues().isEmpty());
    }

    @Test void failedWithdrawalLocksStockUntilTicketIsReviewed() {
        var failed = containers().trade(request(true), () -> CompletableFuture.failedFuture(new IllegalStateException("lost ack")),
                () -> fail());
        assertThrows(CompletionException.class, failed::join);
        var ticket = journal.items().page(1).join().getFirst();
        assertEquals(State.FROZEN, ticket.state());
        assertThrows(CompletionException.class, () -> containers().trade(request(true), () -> fail(), () -> fail()).join());
        assertEquals(new ShopJournal.Review(true, box), journal.review(ticket.id(), true, "operator"));
        containers().refundReviewed(ticket.id()).join();
        assertFalse(journal.review(ticket.id(), true, "operator").applied());
        assertEquals(1, journal.items().readyForOwner(owner).join().size());
        assertFalse(containers().trade(request(true), () -> completedFuture(false), () -> fail()).join());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
    }

    @Test void liquidationVerdictKeepsTheBoxFrozenUntilEverySlotIsReviewed() {
        var checks = journal.pool().writeTransaction(s -> {
            s.execute("UPDATE shop_boxes SET state='FROZEN'");
            var tickets = new java.util.ArrayList<UUID>();
            var op = UUID.randomUUID().toString();
            for (int i = 0; i < 2; i++) {
                var ticket = journal.items().reserve(s, owner, op, "restore/" + i, "part" + i);
                journal.items().freeze(s, ticket);
                s.update("INSERT INTO shop_box_checks VALUES(?,?,?)", p -> p.setString(1, ticket.toString())
                        .setString(2, box.toString()).setString(3, op));
                tickets.add(ticket);
            }
            return tickets;
        });
        assertEquals(new ShopJournal.Review(true, box), journal.review(checks.getFirst(), true, "operator"));
        assertThrows(CompletionException.class, () -> containers().trade(request(true), () -> fail(), () -> fail()).join());
        assertEquals(new ShopJournal.Review(true, box), journal.review(checks.getLast(), false, "operator"));
        assertFalse(journal.review(checks.getLast(), true, "operator").applied());
        assertFalse(containers().trade(request(true), () -> completedFuture(false), () -> fail()).join());
        assertEquals(1, journal.items().readyForOwner(owner).join().size());
    }

    @Test void absentAddonBlocksOnlyLiveIslandAndStripsHistoricalStockByHeight() {
        var bridge = new StorageBridge();
        var world = UUID.randomUUID();
        var other = UUID.randomUUID();
        bridge.attachDatabase(journal.pool(), journal.items());
        journal.pool().writeTransactionVoid(s -> {
            s.execute("CREATE TABLE shop_tombstones(island TEXT,world TEXT,pos INTEGER,settled INTEGER)");
            s.update("INSERT INTO shop_tombstones VALUES (?,?,?,100)", p -> p.setString(1, other.toString())
                    .setString(2, world.toString()).setLong(3, PackedPos.packBlock(43, 7, -5)));
        });
        assertThrows(CompletionException.class, () -> bridge.snapshot(island, true).join());
        var history = bridge.snapshot(other, true).join();
        assertTrue(history.strip(world, 43, 7, -5, 99));
        assertFalse(history.strip(world, 43, 8, -5, 99));
        assertFalse(history.strip(world, 43, 7, -5, 101));
        assertTrue(history.strip(world, 43, 7, -5, 100));
        assertFalse(history.strip(world, 43, 8, -5, 0));
        journal.pool().writeTransactionVoid(s -> {
            s.execute("ALTER TABLE shop_boxes ADD COLUMN world TEXT");
            s.execute("ALTER TABLE shop_boxes ADD COLUMN pos INTEGER");
            s.execute("ALTER TABLE shop_boxes ADD COLUMN other INTEGER");
            s.execute("ALTER TABLE shop_boxes ADD COLUMN op TEXT");
            s.update("UPDATE shop_boxes SET world=?,pos=?,other=?,op='pending',state='STAGED_LIQUIDATION'",
                    p -> p.setString(1, world.toString()).setLong(2, PackedPos.packBlock(1, 2, 3))
                            .setLong(3, PackedPos.packBlock(1, 2, 4)));
        });
        var next = bridge.snapshot(island, false).join();
        assertTrue(next.strip(world, 1, 2, 3, 200));
        assertTrue(next.strip(world, 1, 2, 4, 200));
        assertFalse(next.strip(world, 43, 7, -5, 1));
        assertFalse(history.strip(world, 1, 2, 3, 1));
    }

    @Test void containerTaxDeductsOnSettlementAndRefundsFullGrossOnRollback() {
        var taxedBuy = new Offer(UUID.randomUUID(), box, 1, player, true, "stack", box, 0, 0, 27, plan(true, 2), 50_000);
        assertTrue(containers().trade(taxedBuy, () -> completedFuture(true), () -> fail()).join());
        assertEquals(800, ledger.balanceMinor(wallet, coin));
        assertEquals(1190, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(10, ledger.balanceMinor(AccountId.SYSTEM_TAX, coin));
        var bridge = new StorageBridge();
        bridge.attachDatabase(journal.pool(), journal.items());
        var history = bridge.boxHistory(box, owner, 0, 10).join();
        assertEquals(1, history.total());
        var sale = history.rows().getFirst();
        assertTrue(sale.buying());
        assertEquals(200L, sale.gross());
        assertEquals(10L, sale.tax());
        assertEquals("2:stack", sale.goods());
        var taxedFailedSell = new Offer(UUID.randomUUID(), box, 1, player, false, "stack", box, 0, 0, 27, plan(false, 2), 50_000);
        assertFalse(containers().trade(taxedFailedSell, () -> completedFuture(true), () -> completedFuture(false)).join());
        assertEquals(1190, ledger.balanceMinor(AccountId.player(owner), coin));
        assertEquals(10, ledger.balanceMinor(AccountId.SYSTEM_TAX, coin));
        assertTrue(ShopAudit.check(shop).issues().isEmpty());
    }
}

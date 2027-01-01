package com.aether.shop.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.*;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.app.ShopIntent.Phase;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

final class SettlementRecoveryTest extends ShopFixture {
    @Test void liveReconciliationRequiresAnExistingReceiptAndNeverChargesTwice() {
        var order = order(Side.BUY);
        journal.pool().writeTransactionVoid(s -> s.execute("""
                CREATE TRIGGER interrupted BEFORE INSERT ON shop_items WHEN NEW.state='READY'
                BEGIN SELECT RAISE(ABORT,'lost commit'); END
                """));
        assertThrows(CompletionException.class, () -> shop.trade(order, null, () -> CompletableFuture.completedFuture(true)).join());
        journal.pool().writeTransactionVoid(s -> s.execute("DROP TRIGGER interrupted"));
        var escrow = new EscrowJournal(shop);
        assertFalse(escrow.reconcile(UUID.randomUUID()).join());
        assertTrue(escrow.reconcile(order.quote().operation()).join());
        assertFalse(escrow.reconcile(order.quote().operation()).join());
        assertEquals(880L, ledger.balanceMinor(wallet, coin));
        assertEquals(1, journal.items().readyForOwner(player).join().size());
    }

    @Test void invalidatedAdmissionNeverPaysAndReleasesThePool() {
        var offer = order(Side.BUY);
        var intent = shop.trade(offer, null, () -> {
            assertEquals(Phase.INIT, journal.load(offer.quote().operation()).phase());
            return CompletableFuture.completedFuture(false);
        }).join();
        assertEquals(Phase.ROLLED_BACK, intent.phase());
        assertNull(ledger.durableReceipt(intent.ids().tx()).join());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
    }

    @Test void inboxBeyondPageOneIsOwnerScopedAndStable() {
        var other = UUID.randomUUID();
        journal.pool().writeTransactionVoid(s -> {
            for (int i = 0; i < 73; i++) journal.items().issueReady(s, player, "op" + i, "slot", "stack");
            journal.items().issueReady(s, other, "other", "slot", "private");
        });
        var first = journal.items().readyForOwner(player).join();
        var page = journal.items().readyForOwner(player, 50, 50).join();
        assertEquals(73, page.total());
        assertEquals(73, journal.items().readyForOwner(player, 150, 50).join().total());
        var second = page.rows();
        assertEquals(50, first.size());
        assertEquals(23, second.size());
        assertEquals(73, java.util.stream.Stream.concat(first.stream(), second.stream()).map(t -> t.id()).distinct().count());
        assertTrue(second.stream().allMatch(t -> t.owner().equals(player)));
    }

    @Test void mixedBankConfirmationThenRefundUsesOriginalAccountsAndQuotaId() {
        UUID island = UUID.randomUUID();
        var account = AccountId.island(island);
        ledger.setBalance(UUID.randomUUID(), "test", player, account, coin, 500L, "fund");
        class Routing implements LedgerRoutingPolicy, LedgerRoutingPolicy.ExpenseSettlement {
            boolean frozen;
            boolean reserved;
            boolean routeBoth;
            public CurrencyId currency() { return coin; }
            UUID charge;
            public ResourceScope.Registration reserveCredit(UUID refundId, UUID target, CurrencyId currency) {
                assertEquals(island, target);
                assertEquals(coin, currency);
                if (frozen) return null;
                reserved = true;
                return () -> reserved = false;
            }
            long spent;
            public Decision planIncome(RoutingRequest request, EconomyLedgerService service) {
                throw new AssertionError("Refund must not use income routing");
            }
            public Decision planExpense(RoutingRequest request, EconomyLedgerService service) {
                if (!routeBoth && !request.currency().equals(coin)) return Decision.Direct.INSTANCE;
                assertEquals(island, request.islandId());
                var burn = LedgerTransfer.burn(request.context().txId(), TxChannel.SHOP, "test", player, account,
                        service.currencies().require(request.currency()), request.amountMinor(), "mixed");
                return new Decision.Allow(burn.legs(), null);
            }
            CompletableFuture<Void> ready = CompletableFuture.completedFuture(null);
            public CompletableFuture<Void> recovered() { return ready; }
            public CompletableFuture<Integer> confirmExpense(TransferResult.Committed receipt) {
                charge = receipt.txId();
                spent = -receipt.deltas().get(new TransferResult.BalanceKey(account, coin));
                return CompletableFuture.completedFuture(1);
            }
            public CompletableFuture<Integer> expenseRefunded(UUID tx, UUID id, UUID owner, long amount) {
                assertEquals(island, id);
                assertEquals(player, owner);
                assertEquals(charge, tx);
                assertEquals(spent, amount);
                assertTrue(reserved);
                spent -= amount;
                return CompletableFuture.completedFuture(1);
            }
        }
        var bank = new Routing();
        var binding = scope.own(ledger.registerRoutingPolicy(bank));
        var quote = new MarketQuote(UUID.randomUUID(), player, "mixed", Side.BUY, 1, FundingMode.ROUTED,
                Map.of(coin, 110L, dust, 7L), UUID.randomUUID(), "direct");
        bank.routeBoth = true;
        var invalid = order(Side.BUY).quote();
        var mixed = new MarketQuote(invalid.operation(), player, "mixed", Side.BUY, 1, FundingMode.ROUTED,
                quote.amounts(), quote.catalogEpoch(), "alternate");
        var denied = new Order(mixed, island, allocation("mixed", 1), "mixed", bank, List.of(), TxChannel.SHOP);
        assertThrows(CompletionException.class, () -> shop.trade(denied, null, () -> CompletableFuture.completedFuture(true)).join());
        assertEquals(Phase.ROLLED_BACK, journal.load(mixed.operation()).phase());
        assertEquals(500L, ledger.balanceMinor(account, coin));
        bank.routeBoth = false;
        var paid = shop.trade(new Order(quote, island, allocation("mixed", 1), "mixed", bank, List.of(), TxChannel.SHOP), null, () -> CompletableFuture.completedFuture(true)).join();
        assertEquals(390L, ledger.balanceMinor(account, coin));
        assertEquals(993L, ledger.balanceMinor(wallet, dust));
        assertEquals(110L, bank.spent);
        bank.frozen = true;
        assertEquals(Phase.SETTLED, shop.refund(paid.op(), "admin").join().phase());
        bank.frozen = false;
        binding.close();
        assertEquals(Phase.SETTLED, shop.refund(paid.op(), "admin").join().phase());
        assertNull(ledger.durableReceipt(paid.ids().refund()).join());
        assertEquals(390L, ledger.balanceMinor(account, coin));
        assertEquals(State.READY, journal.items().findById(paid.ids().delivery()).join().state());
        scope.own(ledger.registerRoutingPolicy(bank));
        assertEquals(Phase.ROLLED_BACK, shop.refund(paid.op(), "admin").join().phase());
        assertFalse(bank.reserved);
        assertEquals(0L, bank.spent);
        assertEquals(500L, ledger.balanceMinor(account, coin));
        assertEquals(1000L, ledger.balanceMinor(wallet, coin));
        assertEquals(1000L, ledger.balanceMinor(wallet, dust));
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());

        var standby = new MarketQuote(UUID.randomUUID(), player, "mixed", Side.BUY, 1, FundingMode.ROUTED,
                quote.amounts(), UUID.randomUUID(), "direct");
        var charged = shop.trade(new Order(standby, island, allocation("mixed", 1), "mixed", bank, List.of(),
                TxChannel.SHOP), null, () -> CompletableFuture.completedFuture(true)).join();
        journal.startRefund(charged.op(), "admin");
        bank.ready = new CompletableFuture<>();
        var problem = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        shop.recover((id, error) -> problem.set(error)).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        assertEquals(Phase.REFUNDING, journal.load(charged.op()).phase());
        assertTrue(journal.items().readyForOwner(player).join().isEmpty());
        assertEquals(Phase.SETTLED, shop.trade(new Order(new MarketQuote(UUID.randomUUID(), player, "direct", Side.BUY, 1, FundingMode.WALLET_ONLY,
                Map.of(coin, 10L), UUID.randomUUID(), "direct"), null, allocation("plain", 1), "plain", bank, List.of(), TxChannel.SHOP), null, () -> CompletableFuture.completedFuture(true)).join().phase());
        bank.ready.complete(null);
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (journal.load(charged.op()).phase() == Phase.REFUNDING && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        assertNull(problem.get());
        assertEquals(Phase.ROLLED_BACK, journal.load(charged.op()).phase());
        assertEquals(500, ledger.balanceMinor(account, coin));
    }
}

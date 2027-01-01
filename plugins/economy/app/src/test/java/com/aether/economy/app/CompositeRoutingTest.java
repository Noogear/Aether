package com.aether.economy.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.*;
import com.aether.gameplay.economy.LedgerRoutingPolicy.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class CompositeRoutingTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID island = UUID.randomUUID();
    private final CurrencyId coin = CurrencyId.COINS;
    private final CurrencyId dust = CurrencyId.of("stardust");
    private final AccountId bank = AccountId.island(island);
    private final AccountId wallet = AccountId.player(actor);
    private final AtomicInteger held = new AtomicInteger();

    private CompositeRoutingRequest request(UUID tx, long price) {
        return new CompositeRoutingRequest(new Context(tx, TxChannel.SHOP, "shop", "test"),
                actor, actor, island, Map.of(coin, price, dust, 7L));
    }

    private LedgerRoutingPolicy policy() {
        return new LedgerRoutingPolicy() {
            public Decision planIncome(RoutingRequest part, EconomyLedgerService ledger) {
                return Decision.Direct.INSTANCE;
            }
            public Decision planExpense(RoutingRequest part, EconomyLedgerService ledger) {
                if (part.currency().equals(dust)) return Decision.Direct.INSTANCE;
                held.incrementAndGet();
                var tx = LedgerTransfer.burn(part.context().txId(), TxChannel.SHOP, "shop", actor,
                        bank, ledger.currencies().require(coin), part.amountMinor(), "test");
                return new Decision.Allow(tx.legs(), held::decrementAndGet, held::decrementAndGet);
            }
        };
    }

    @Test void treasuryAndWalletCommitAndReverseTogether(@TempDir Path dir) {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var tx = UUID.randomUUID();
        try (var io = new BackgroundIoExecutor("mixed", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("mixed.db"), "mixed"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                ledger.registerRoutingPolicy(policy());
                ledger.setBalance(UUID.randomUUID(), "test", actor, bank, coin, 100L, "start");
                assertEquals(EconomyError.INSUFFICIENT_FUNDS, assertInstanceOf(TransferResult.Rejected.class,
                        ledger.routeCompositeExpense(request(UUID.randomUUID(), 20L))).error());
                assertEquals(0, held.get());
                ledger.setBalance(UUID.randomUUID(), "test", actor, wallet, dust, 7L, "start");
                assertThrows(IllegalStateException.class, () -> ledger.routeCompositeExpense(request(tx, 20L),
                        transfer -> { throw new IllegalStateException("local storage offline"); }));
                assertEquals(0, held.get());
                assertEquals(100, ledger.balanceMinor(bank, coin));
                assertTrue(ledger.routeCompositeExpense(request(tx, 20L)).isCommitted());
                conflict(ledger, tx);
                ledger.flush().join();
                conflict(ledger, tx);
                assertEquals(0, held.get());
            }
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                ledger.registerRoutingPolicy(policy());
                conflict(ledger, tx);
                var receipt = ledger.durableReceipt(tx).join();
                assertNotNull(receipt);
                assertEquals(80L, ledger.balanceMinor(bank, coin));
                assertEquals(0L, ledger.balanceMinor(wallet, dust));
                var refund = new LedgerTransfer(UUID.randomUUID(), TxChannel.REFUND, "shop", actor,
                        receipt.refundAllLegs(ledger.currencies()), "reverse");
                assertTrue(ledger.submit(refund).join().isCommitted());
                assertTrue(ledger.submit(refund).join().isCommitted());
                assertEquals(100L, ledger.balanceMinor(bank, coin));
                assertEquals(7L, ledger.balanceMinor(wallet, dust));
                assertEquals(10000L, ledger.balanceMinor(wallet, coin));
            }
        }
    }

    private void conflict(EconomyLedgerService ledger, UUID tx) {
        assertEquals(EconomyError.IDEMPOTENCY_CONFLICT, assertInstanceOf(TransferResult.Rejected.class,
                ledger.routeCompositeExpense(request(tx, 21L))).error());
    }
}

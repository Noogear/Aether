package com.aether.economy.app;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherEconomyTest {

    @Test
    void thinEconomyPluginHasZeroNmsNettySqlRawYamlOrRawJavaPluginBytecode() {
        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(AetherEconomyPlugin.class);
        assertTrue(guard.classCount() >= 6);
        guard.assertNoPackageCycles("com.aether.economy.app");
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoDirectSubclassOf("org.bukkit.plugin.java.JavaPlugin");
        guard.assertNoDependencyOn(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "ca.spottedleaf.concurrentutil.",
                "com.aether.engine.internal.",
                "io.netty.",
                "java.sql.",
                "javax.sql.",
                "com.zaxxer.hikari.",
                "org.yaml.snakeyaml.",
                "org.snakeyaml.",
                "com.github.retrooper.packetevents.",
                "net.momirealms.sparrow."
        ));
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
    }

    @Test
    void sqliteWalLedgerSupportsTaxedTransfersIdempotencyReloadRecoveryAndReports(@TempDir Path tempDir) throws Exception {
        com.aether.core.config.ConfigDiagnostics cfgDiag = new com.aether.core.config.ConfigDiagnostics();
        EconomyConfig config = EconomyConfig.codec(tempDir).decode(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")
        ), cfgDiag);
        assertEquals(0, cfgDiag.errorCount(), cfgDiag::formatReport);
        assertEquals(0, cfgDiag.warningCount(), cfgDiag::formatReport);
        assertEquals(com.aether.core.db.SqlDialect.SQLITE, config.database().dialect());
        CurrencySpec coins = config.currencies().require(CurrencyId.COINS);
        Path dbFile = tempDir.resolve("economy.db");

        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        AccountId aliceAcc = AccountId.player(alice);
        AccountId bobAcc = AccountId.player(bob);
        UUID payTxId = UUID.randomUUID();
        LedgerTransfer payTx = LedgerTransfer.pay(payTxId, "Test", alice, bob, coins, 5_000L, 50L, "trade");

        assertEquals("aether:coins", CurrencyId.COINS.key().asString());

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("eco-test-io", 8);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-test"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            try (MemoryBackedLedger ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                throw new AssertionError(ex);
            })) {
                ledger.onPlayerJoin(alice, "Alice");
                ledger.onPlayerJoin(bob, "Bob");
                assertEquals(alice, ledger.findPlayerByName("alice"));

                // Default starting balance = 100.00 (10_000 minor)
                assertEquals(10_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));

                // Taxed P2P transfer: Alice sends 50.00 (5000 minor) with 1% tax (50 minor)
                long tax = MoneyMath128.multiplyPpm(5_000L, coins.rules().payTaxPpm(), MoneyMath128.Rounding.HALF_UP);
                assertEquals(50L, tax);

                TransferResult.Committed first = assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(payTx));
                assertFalse(first.idempotentReplay());
                assertEquals(5_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));
                assertEquals(14_950L, ledger.balanceMinor(bobAcc, CurrencyId.COINS));

                // In-memory idempotent replay does not double-charge
                TransferResult.Committed replay = assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(payTx));
                assertTrue(replay.idempotentReplay());
                assertEquals(5_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));

                // Overdraft rejected atomically without mutating state
                LedgerTransfer overdraft = LedgerTransfer.burn(UUID.randomUUID(), TxChannel.SHOP, "Shop", alice, aliceAcc, coins, 999_999L, "fail");
                TransferResult.Rejected rej = assertInstanceOf(TransferResult.Rejected.class, ledger.executeAtomic(overdraft));
                assertEquals(EconomyError.INSUFFICIENT_FUNDS, rej.error());
                assertEquals(5_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));

                // Toggle pay blocked + flush pending writes before querying cached reports
                assertTrue(ledger.togglePayBlocked(bob, "Bob"));
                assertTrue(ledger.isPayBlocked(bob));
                ledger.onPlayerQuit(bob);
                ledger.flushPending();

                // Async leaderboard, history, and total supply
                List<EconomyReportService.BalanceRow> top = ledger.leaderboard(CurrencyId.COINS, 1, 10).get(5, TimeUnit.SECONDS);
                assertEquals(2, top.size());
                assertEquals(bob, top.get(0).playerId());
                assertEquals("Bob", top.get(0).playerName());
                assertEquals(14_950L, top.get(0).balanceMinor());

                List<EconomyReportService.LedgerRecord> history = ledger.playerHistory(alice, 1, 10).get(5, TimeUnit.SECONDS);
                assertEquals(1, history.size());
                assertEquals(-5_000L, history.get(0).deltaMinor());

                long supply = ledger.totalSupply(CurrencyId.COINS).get(5, TimeUnit.SECONDS);
                assertEquals(19_950L, supply);
            }
        }

        // Cold restart verifies lazy LRU loading + durable cross-restart idempotency replay
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("eco-reload-io", 4);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-reload"), io);
             MemoryBackedLedger reloaded = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                 throw new AssertionError(ex);
             })) {
            assertEquals(5_000L, reloaded.balanceMinor(aliceAcc, CurrencyId.COINS));
            assertEquals(14_950L, reloaded.balanceMinor(bobAcc, CurrencyId.COINS));
            assertTrue(reloaded.isPayBlocked(bob));
            assertEquals(bob, reloaded.findPlayerByName("BOB"));

            // Cross-restart replay of payTxId must NOT double-charge Alice
            TransferResult.Committed durableReplay = assertInstanceOf(TransferResult.Committed.class, reloaded.executeAtomic(payTx));
            assertTrue(durableReplay.idempotentReplay());
            assertEquals(5_000L, reloaded.balanceMinor(aliceAcc, CurrencyId.COINS));
            assertEquals(14_950L, reloaded.balanceMinor(bobAcc, CurrencyId.COINS));
        }
    }
}

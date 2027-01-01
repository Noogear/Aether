package com.aether.economy.app;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherEconomyTest {

    @Test
    void thinEconomyPluginHasZeroNmsNettySqlRawYamlOrRawJavaPluginBytecode() {
        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(AetherEconomyPlugin.class);
        assertTrue(guard.classCount() >= 6);
        guard.assertNoPackageCycles("com.aether.economy.app");
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoPublicListener();
        guard.assertNoDirectSubclassOf("org.bukkit.plugin.java.JavaPlugin");
        guard.assertPublicApiNeverExposes(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "it.unimi.dsi.fastutil.",
                "com.github.benmanes.caffeine.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer."
        ));
        guard.assertNoDependencyOn(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "ca.spottedleaf.concurrentutil.",
                "com.aether.engine.internal.",
                "com.aether.engine.ui.view.internal.",
                "io.netty.",
                "java.sql.",
                "javax.sql.",
                "com.zaxxer.hikari.",
                "org.yaml.snakeyaml.",
                "org.snakeyaml.",
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer."
        ));
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Server", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Server", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        guard.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
    }

    @Test
    void receiptsKeepCurrencyAndZeroAdjustmentsAcrossRestart(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decode(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")), new ConfigDiagnostics());
        var user = UUID.randomUUID();
        var wallet = AccountId.player(user);
        var zero = UUID.randomUUID();
        var coins = CurrencyId.COINS;
        var dust = CurrencyId.of("stardust");
        var tx = new LedgerTransfer(UUID.randomUUID(), TxChannel.ADMIN, "test", user, List.of(
                new LedgerTransfer.Leg(wallet, coins, 50, true, 100000),
                new LedgerTransfer.Leg(wallet, dust, 7, true, 100000),
                new LedgerTransfer.Leg(AccountId.system("project=x;y|z"), coins, -50, false, Long.MAX_VALUE)), "mixed");
        try (var sessions = SessionRegistry.forStandalone(); var io = new BackgroundIoExecutor("receipts", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("eco.db"), "eco"), io)) {
            EconomySchema.initialize(pool);
            for (boolean restart : List.of(false, true)) {
                try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                    var adjustment = ledger.setBalance(zero, "test", user, wallet, coins, 10000, "noop");
                    assertEquals(restart, assertInstanceOf(TransferResult.Committed.class, adjustment).idempotentReplay());
                    assertEquals(EconomyError.IDEMPOTENCY_CONFLICT, assertInstanceOf(TransferResult.Rejected.class,
                            ledger.setBalance(zero, "test", user, wallet, coins, 10001, "different target")).error());
                    var gate = new java.util.concurrent.CompletableFuture<Void>();
                    var pending = ledger.submit(() -> {
                        gate.join();
                        return ledger.executeAtomic(tx);
                    });
                    var barrier = ledger.flush();
                    assertFalse(barrier.isDone());
                    gate.complete(null);
                    barrier.get(5, TimeUnit.SECONDS);
                    org.junit.jupiter.api.Assertions.assertNotNull(ledger.durableReceipt(tx.txId()).join());
                    var receipt = assertInstanceOf(TransferResult.Committed.class, pending.get(5, TimeUnit.SECONDS));
                    assertEquals(restart, receipt.idempotentReplay());
                    assertEquals(50L, receipt.deltas().get(new TransferResult.BalanceKey(wallet, coins)));
                    assertEquals(7L, receipt.deltas().get(new TransferResult.BalanceKey(wallet, dust)));
                    assertEquals(10050L, ledger.balanceMinor(wallet, coins));
                    assertEquals(10050L, receipt.postBalances().get(new TransferResult.BalanceKey(wallet, coins)));
                    if (!restart) {
                        ledger.attach(sessions.attachSynthetic(user, null), "OldName", Runnable::run);
                        ledger.flush().join();
                        assertEquals(user, ledger.findPlayerByName("oldname"));
                        sessions.detachPlayer(user);
                        ledger.attach(sessions.attachSynthetic(user, null), "NewName", Runnable::run);
                    }
                    assertNull(ledger.findPlayerByName("OldName"));
                    assertEquals(user, ledger.findPlayerByName("newname"));
                }
            }
        }
    }

    @Test
    void sqliteWalLedgerSupportsTaxedTransfersIdempotencyReloadRecoveryAndReports(@TempDir Path tempDir) throws Exception {
        ConfigDiagnostics cfgDiag = new ConfigDiagnostics();
        EconomyConfig config = EconomyConfig.codec(tempDir).decode(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")
        ), cfgDiag);
        assertEquals(0, cfgDiag.errorCount(), cfgDiag::formatReport);
        assertEquals(0, cfgDiag.warningCount(), cfgDiag::formatReport);
        assertEquals(SqlDialect.SQLITE, config.database().dialect());
        CurrencySpec coins = config.currencies().require(CurrencyId.COINS);
        Path dbFile = tempDir.resolve("economy.db");

        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        AccountId aliceAcc = AccountId.player(alice);
        AccountId bobAcc = AccountId.player(bob);
        UUID payTxId = UUID.randomUUID();
        LedgerTransfer payTx = LedgerTransfer.pay(payTxId, "Test", alice, bob, coins, 5_000L, 50L, "trade");

        assertEquals("aether:coins", CurrencyId.COINS.key().asString());

        try (var sessions = SessionRegistry.forStandalone();
             BackgroundIoExecutor io = new BackgroundIoExecutor("eco-test-io", 8);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-test"), io)) {
            EconomySchema.initialize(pool);
            try (MemoryBackedLedger ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                throw new AssertionError(ex);
            })) {
                ledger.attach(sessions.attachSynthetic(alice, null), "Alice", Runnable::run);
                ledger.attach(sessions.attachSynthetic(bob, null), "Bob", Runnable::run);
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
                ledger.release(sessions.require(bob));
                ledger.flush().join();

                // Async leaderboard, history, and total supply
                assertThrows(IllegalArgumentException.class, () -> ledger.reports().leaderboard(CurrencyId.COINS, 0, 10));
                assertThrows(IllegalArgumentException.class, () -> ledger.reports().playerHistory(alice, 1, 51));
                List<EconomyReportService.BalanceRow> top = ledger.reports().leaderboard(CurrencyId.COINS, 1, 10).get(5, TimeUnit.SECONDS);
                assertEquals(2, top.size());
                assertEquals(bob, top.get(0).playerId());
                assertEquals("Bob", top.get(0).playerName());
                assertEquals(14_950L, top.get(0).balanceMinor());

                List<EconomyReportService.LedgerRecord> history = ledger.reports().playerHistory(alice, 1, 10).get(5, TimeUnit.SECONDS);
                assertEquals(1, history.size());
                assertEquals(-5_000L, history.get(0).deltaMinor());
                assertEquals(history, ledger.reports().accountHistory(aliceAcc, EconomyReportService.HistoryFilter.ALL, 1, 10).get(5, TimeUnit.SECONDS));
                var outgoing = new EconomyReportService.HistoryFilter(EconomyReportService.Direction.DEBIT,
                        alice, java.util.Set.of(TxChannel.PAY, TxChannel.SHOP));
                var incoming = new EconomyReportService.HistoryFilter(EconomyReportService.Direction.CREDIT, null, java.util.Set.of());
                var machines = new EconomyReportService.HistoryFilter(EconomyReportService.Direction.ANY,
                        null, java.util.Set.of(TxChannel.MINION, TxChannel.CHEST_SELL));
                assertEquals(history, ledger.reports().accountHistory(aliceAcc, outgoing, 1, 1).join());
                assertTrue(ledger.reports().accountHistory(aliceAcc, incoming, 1, 1).join().isEmpty());
                assertTrue(ledger.reports().accountHistory(aliceAcc, machines, 1, 1).join().isEmpty());
                assertEquals(1, ledger.reports().accountHistory(AccountId.player(bob), incoming, 1, 1).join().size());
                assertEquals(0L, ledger.balanceMinor(AccountId.island(alice), CurrencyId.COINS));
                assertTrue(ledger.reports().accountHistory(AccountId.island(alice), EconomyReportService.HistoryFilter.ALL, 1, 10).get(5, TimeUnit.SECONDS).isEmpty());
                assertTrue(ledger.reports().accountHistory(aliceAcc, EconomyReportService.HistoryFilter.ALL, Integer.MAX_VALUE, 50).get(5, TimeUnit.SECONDS).isEmpty());

                long supply = ledger.reports().totalSupply(CurrencyId.COINS).get(5, TimeUnit.SECONDS);
                assertEquals(19_950L, supply);
                assertTrue(ledger.reports().islandBalances(coins.id()).join().isEmpty());
                UUID island = UUID.randomUUID();
                assertInstanceOf(TransferResult.Committed.class, ledger.setBalance(UUID.randomUUID(), "test", alice,
                        AccountId.island(island), coins.id(), 700, "island"));
                ledger.flush().join();
                assertEquals(List.of(new EconomyReportService.IslandBalance(island, 700)),
                        ledger.reports().islandBalances(coins.id()).join());
                assertEquals(700L, ledger.reports().netSince(AccountId.island(island), coins.id(), 0L).join());
                assertEquals(0L, ledger.reports().netSince(AccountId.island(island), coins.id(), Long.MAX_VALUE).join());
            }
            // Daily island settlement IDs can be replayed after a long shutdown.
            pool.writeTransactionVoid(s -> s.execute("UPDATE aethereco_tx_idempotency SET ts_ms=1"));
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

    @Test
    void invalidEconomyConfigReportsDiagnosticsAndRapidReconnectPreservesOnlineSession(@TempDir Path tempDir) throws Exception {
        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        EconomyConfig bad = EconomyConfig.codec(tempDir).decode(YamlLoader.parseString("""
                currencies:
                  a: { display-name: A, symbol: "$", scale: 2, default-balance-minor: 500, max-balance-minor: 100 }
                  b: { display-name: B, symbol: "B", scale: 2, default-balance-minor: 10, max-balance-minor: 100, vault-primary: true }
                  c: { display-name: C, symbol: "C", scale: 2, default-balance-minor: 10, max-balance-minor: 100, vault-primary: true }
                """), badDiag);
        assertNull(bad);
        assertTrue(badDiag.errorCount() >= 2, badDiag::formatReport);

        EconomyConfig config = EconomyConfig.codec(tempDir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")
        ));
        Path dbFile = tempDir.resolve("reconnect.db");
        UUID player = UUID.randomUUID();
        AccountId account = AccountId.player(player);
        try (var registry = SessionRegistry.forStandalone();
             BackgroundIoExecutor io = new BackgroundIoExecutor("eco-reconn-io", 4);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-reconn"), io)) {
            EconomySchema.initialize(pool);
            try (MemoryBackedLedger ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                throw new AssertionError(ex);
            })) {
                var session = registry.attachSynthetic(player, null);
                var queued = new java.util.ArrayDeque<Runnable>();
                ledger.attach(session, "Charlie", queued::add);
                ledger.attach(session, "Charlie", queued::add);
                assertEquals(1, queued.size());
                ledger.release(session);
                queued.remove().run();
                assertNull(ledger.findPlayerByName("Charlie"));
                assertThrows(IllegalStateException.class, () -> ledger.attach(session, "Charlie", task -> {
                    throw new IllegalStateException("closed");
                }));
                assertNull(ledger.findPlayerByName("Charlie"));
                ledger.attach(session, "Charlie", Runnable::run);
                assertEquals(player, ledger.findPlayerByName("Charlie"));
                CountDownLatch start = new CountDownLatch(1);
                var t1 = io.run(() -> {
                    awaitLatch(start);
                    for (int i = 0; i < 25; i++) ledger.release(session);
                });
                var t2 = io.run(() -> {
                    awaitLatch(start);
                    for (int i = 0; i < 25; i++) ledger.attach(session, "Charlie", Runnable::run);
                });
                start.countDown();
                t1.get(5, TimeUnit.SECONDS);
                t2.get(5, TimeUnit.SECONDS);
                // Final deterministic join after rapid reconnect storm restores clean online balance
                ledger.attach(session, "Charlie", Runnable::run);
                assertEquals(player, ledger.findPlayerByName("Charlie"));
                assertEquals(10_000L, ledger.balanceMinor(account, CurrencyId.COINS));
                ledger.release(session);
                assertEquals(player, ledger.findPlayerByName("Charlie"));
            }
        }
    }

    @Test
    void replacedJoinCannotWriteNameAndStripeContentionCannotDiscardBalances(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var pause = new java.util.concurrent.atomic.AtomicBoolean();
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        UUID player = UUID.randomUUID();
        var account = AccountId.player(player);
        var stripes = new AccountStripes();
        var other = AccountId.player(UUID.randomUUID());
        while (other.equals(account) || stripes.stripeOf(account) != stripes.stripeOf(other)) {
            other = AccountId.player(UUID.randomUUID());
        }
        try (var registry = SessionRegistry.forStandalone(); var io = new BackgroundIoExecutor("replaced", 4);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("replaced.db"), "eco"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(() -> {
                if (pause.compareAndSet(true, false)) {
                    entered.countDown();
                    awaitLatch(resume);
                }
                return config.currencies();
            }, pool, io, e -> { throw new AssertionError(e); })) {
                var old = registry.attachSynthetic(player, null);
                pause.set(true);
                var loading = io.run(() -> ledger.attach(old, "OldUser", Runnable::run));
                var queued = new java.util.ArrayDeque<Runnable>();
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS));
                    assertInstanceOf(TransferResult.Committed.class, ledger.setBalance(UUID.randomUUID(), "test",
                            null, other, CurrencyId.COINS, 30, "same stripe"));
                    registry.detachPlayer(player);
                    ledger.attach(registry.attachSynthetic(player, null), "NewUser", queued::add);
                    ledger.release(old);
                } finally {
                    resume.countDown();
                }
                loading.get(5, TimeUnit.SECONDS);
                assertNull(ledger.findPlayerByName("OldUser"));
                assertEquals(10_000L, ledger.balanceIfReady(account, CurrencyId.COINS));
                queued.remove().run();
                ledger.flush().join();
                assertEquals(player, ledger.findPlayerByName("NewUser"));
                assertNull(ledger.findPlayerByName("OldUser"));
            }
        }
    }

    @Test
    void singleWorkerClaimsQueuedColdReadAndDoesNotReloadIt(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var account = AccountId.player(UUID.randomUUID());
        try (var io = new BackgroundIoExecutor("cold-single", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("single.db"), "eco"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(() -> {
                calls.incrementAndGet();
                return config.currencies();
            }, pool, io, e -> { throw new AssertionError(e); })) {
                calls.set(0);
                io.run(() -> {
                    assertNull(ledger.balanceIfReady(account, CurrencyId.COINS));
                    var cancelled = ledger.balanceAsync(account, CurrencyId.COINS);
                    var waiting = ledger.balanceAsync(account, CurrencyId.COINS);
                    assertFalse(waiting.isDone());
                    assertTrue(cancelled.cancel(false));
                    assertEquals(10_000L, ledger.balanceMinor(account, CurrencyId.COINS));
                    assertEquals(10_000L, waiting.resultNow());
                    assertEquals(10_000L, ledger.balanceAsync(account, CurrencyId.COINS).resultNow());
                    assertEquals(10_000L, ledger.balanceIfReady(account, CurrencyId.COINS));
                }).get(5, TimeUnit.SECONDS);
                io.run(() -> {}).get(5, TimeUnit.SECONDS);
                assertEquals(5, calls.get());
            }
        }
    }

    @Test
    void concurrentColdReadsShareOneAccountLoad(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var entered = new CountDownLatch(4);
        var account = AccountId.player(UUID.randomUUID());
        try (var io = new BackgroundIoExecutor("coalesce", 4);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("cold.db"), "eco"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(() -> {
                calls.incrementAndGet();
                return config.currencies();
            }, pool, io, e -> { throw new AssertionError(e); })) {
                calls.set(0);
                var reads = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Long>>();
                for (int i = 0; i < 4; i++) {
                    reads.add(io.supply(() -> {
                        entered.countDown();
                        awaitLatch(entered);
                        return ledger.balanceMinor(account, CurrencyId.COINS);
                    }));
                }
                for (var read : reads) assertEquals(10_000L, read.get(5, TimeUnit.SECONDS));
                // Four currency validations and one snapshot used for the account-wide query.
                assertEquals(5, calls.get());
            }
        }
    }

    @Test
    void zeroNetIsRejectedBeforeConfirmationAndOnlySqliteIsAccepted(@TempDir Path dir) {
        assertEquals(0L, EconomyPlayerCommands.payableTax(1, 0).orElseThrow());
        assertEquals(0L, EconomyPlayerCommands.payableTax(1, 499_999).orElseThrow());
        assertTrue(EconomyPlayerCommands.payableTax(1, 500_000).isEmpty());
        assertEquals(1L, EconomyPlayerCommands.payableTax(2, 500_000).orElseThrow());
        assertTrue(EconomyPlayerCommands.payableTax(100, 1_000_000).isEmpty());
        for (String type : List.of("mariadb", "postgresql")) {
            var diag = new ConfigDiagnostics();
            var node = YamlLoader.parseString("database: {type: " + type + ", database: test}");
            assertNull(EconomyConfig.codec(dir).decode(node, diag));
            assertTrue(diag.formatReport().contains("requires SQLite"), diag::formatReport);
        }
    }

    @Test
    void liveLedgerKeepsTheSameDenominationAndBankEligibility(@TempDir Path dir) throws Exception {
        var codec = EconomyConfig.codec(dir);
        String yaml;
        try (var stream = AetherEconomyPlugin.class.getResourceAsStream("/config.yml")) {
            yaml = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        var live = codec.decodeOrThrow(YamlLoader.parseString(yaml));
        EconomyConfig.validateReload(live, codec.decodeOrThrow(YamlLoader.parseString(yaml)));
        for (String changed : List.of(yaml.replace("scale: 2", "scale: 3"),
                yaml.replace("island-bank-allowed: true", "island-bank-allowed: false"))) {
            var candidate = codec.decodeOrThrow(YamlLoader.parseString(changed));
            assertThrows(IllegalArgumentException.class,
                    () -> EconomyConfig.validateReload(live, candidate));
        }
    }

    @Test
    void incompatibleLedgerIsRejectedWithoutModifyingItsRows(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("schema", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("existing.db"), "existing"), io)) {
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE aethereco_accounts (original TEXT)");
                s.execute("INSERT INTO aethereco_accounts VALUES ('intact')");
            });
            assertThrows(com.aether.core.db.UncheckedSqlException.class,
                    () -> EconomySchema.initialize(pool));
            assertEquals("intact", pool.read(s -> s.queryOne("SELECT original FROM aethereco_accounts",
                    com.aether.core.db.SqlSession.ParamBinder.NONE, r -> r.getString(1))));
        }
    }

    @Test
    void immediateTransfersRejectColdAccountsAndKeepDurableReplay(@TempDir Path dir) {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coin = config.currencies().require(CurrencyId.COINS);
        var player = UUID.randomUUID();
        var account = AccountId.player(player);
        java.util.function.Function<UUID, LedgerTransfer> debit = id -> LedgerTransfer.burn(id, TxChannel.VAULT,
                "test", player, account, coin, 75L, "withdraw");
        try (var io = new BackgroundIoExecutor("immediate", 2);
             var pool = new DatabasePool(new DatabaseConfig(SqlDialect.SQLITE, "jdbc:sqlite:" + dir.resolve("immediate.db"),
                     null, null, 1, 1000, "immediate"), io)) {
            EconomySchema.initialize(pool);
            pool.writeTransactionVoid(s -> s.execute("""
                    WITH RECURSIVE ids(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM ids WHERE x<100000)
                    INSERT INTO aethereco_tx_idempotency
                    SELECT printf('00000000-0000-0000-0000-%012d',x),x FROM ids
                    """));
            UUID tx;
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                assertEquals(com.aether.gameplay.economy.EconomyError.STORAGE_BUSY,
                        assertInstanceOf(TransferResult.Rejected.class, ledger.tryNewTransfer(debit)).error());
                ledger.preload(player);
                assertNull(ledger.findPlayerByName("Immediate"));
                try (var registry = SessionRegistry.forStandalone()) {
                    var old = registry.attachSynthetic(player, null);
                    ledger.attach(old, "OldUser", Runnable::run);
                    registry.detachPlayer(player);
                    ledger.attach(registry.attachSynthetic(player, null), "Immediate", Runnable::run);
                    ledger.release(old);
                    assertEquals(player, ledger.findPlayerByName("Immediate"));
                    assertNull(ledger.findPlayerByName("OldUser"));
                }
                assertEquals(10_000L, ledger.balanceIfReady(account, coin.id()));
                // Occupy the only read connection. Any synchronous lookup would time out.
                var paid = pool.read(s -> assertInstanceOf(TransferResult.Committed.class, ledger.tryNewTransfer(debit)));
                tx = paid.txId();
                ledger.confirm(paid).join();
                assertTrue(assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(debit.apply(tx))).idempotentReplay());
                assertEquals(9_925L, ledger.balanceIfReady(account, coin.id()));
            }
            try (var restarted = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                assertTrue(assertInstanceOf(TransferResult.Committed.class, restarted.executeAtomic(debit.apply(tx))).idempotentReplay());
                assertEquals(9_925L, restarted.balanceMinor(account, coin.id()));
                var concurrent = debit.apply(UUID.randomUUID());
                var first = restarted.submit(concurrent);
                var second = restarted.submit(concurrent);
                assertTrue(assertInstanceOf(TransferResult.Committed.class, first.join()).idempotentReplay()
                        != assertInstanceOf(TransferResult.Committed.class, second.join()).idempotentReplay());
                assertEquals(9_850L, restarted.balanceMinor(account, coin.id()));
            }
        }
    }

    @Test
    void invalidExpenseReleasesReservationBeforeAnythingIsPosted(@TempDir Path dir) {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coin = config.currencies().require(CurrencyId.COINS);
        var released = new java.util.concurrent.atomic.AtomicInteger();
        UUID actor = UUID.randomUUID(), tx = UUID.randomUUID();
        var account = AccountId.player(actor);
        var context = new LedgerRoutingPolicy.Context(tx, TxChannel.ISLAND_BANK, "test", "cost");
        var request = new LedgerRoutingPolicy.RoutingRequest(context, actor, actor, null, coin.id(), 100L);
        try (var io = new BackgroundIoExecutor("route", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("amount.db"), "routes"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                var binding = ledger.registerRoutingPolicy(new LedgerRoutingPolicy() {
                    public Decision planIncome(RoutingRequest req, EconomyLedgerService service) { return Decision.Direct.INSTANCE; }
                    public Decision planExpense(RoutingRequest req, EconomyLedgerService service) {
                        var wrong = LedgerTransfer.burn(tx, context.channel(), "test", actor, account, coin, 101L, "cost");
                        return new Decision.Allow(wrong.legs(), null, released::incrementAndGet);
                    }
                });
                var rejected = assertInstanceOf(TransferResult.Rejected.class, ledger.routeExpense(request));
                assertEquals(EconomyError.ROUTING_REJECTED, rejected.error());
                assertEquals(1, released.get());
                assertEquals(10000L, ledger.balanceMinor(account, coin.id()));
                assertNull(ledger.durableReceipt(tx).join());
                binding.close();
                var paid = assertInstanceOf(TransferResult.Committed.class, ledger.routeExpense(request));
                ledger.confirm(paid).join();
                assertEquals(paid.deltas(), ledger.durableReceipt(tx).join().deltas());
            }
        }
    }

    @Test
    void failedRouteHookPreservesDebitsAndRetriesWithoutAnotherCharge(@TempDir Path dir) {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coin = config.currencies().require(CurrencyId.COINS);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        UUID actor = UUID.randomUUID(), tx = UUID.randomUUID();
        var account = AccountId.player(actor);
        var context = new LedgerRoutingPolicy.Context(tx, TxChannel.ISLAND_BANK, "test", "cost");
        var request = new LedgerRoutingPolicy.RoutingRequest(context, actor, actor, null, coin.id(), 100L);
        try (var io = new BackgroundIoExecutor("route", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("routes.db"), "routes"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                ledger.registerRoutingPolicy(new LedgerRoutingPolicy() {
                    public Decision planIncome(RoutingRequest req, EconomyLedgerService service) {
                        throw new AssertionError("Expected an expense");
                    }

                    public Decision planExpense(RoutingRequest req, EconomyLedgerService service) {
                        var expense = LedgerTransfer.burn(tx, context.channel(), "test", actor, account, coin, 100L, "cost");
                        return new Decision.Allow(expense.legs(), () -> {
                            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("retry");
                        });
                    }
                });
                assertNull(ledger.durableReceipt(tx).join());
                var paid = assertInstanceOf(TransferResult.Committed.class, ledger.routeExpense(request));
                assertEquals(-100L, paid.deltas().get(new TransferResult.BalanceKey(account, coin.id())));
                ledger.flush().join();
                assertEquals(paid.deltas(), ledger.durableReceipt(tx).join().deltas());
                assertTrue(assertInstanceOf(TransferResult.Committed.class, ledger.routeExpense(request)).idempotentReplay());
                ledger.flush().join();
                assertEquals(2, attempts.get());
                assertEquals(9900L, ledger.balanceMinor(account, coin.id()));
            }
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void ledgerReceiptRejectsAmbiguousRepeatAndRollsBackWithBatch(@TempDir Path dir) {
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("ledger-retry", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("retry.db"), "retry"), io)) {
            EconomySchema.initialize(pool);
            pool.writeTransactionVoid(s -> assertTrue(LedgerPersistence.claimFlush(s, "first")));
            pool.writeTransactionVoid(s -> assertFalse(LedgerPersistence.claimFlush(s, "first")));
            assertThrows(RuntimeException.class, () -> pool.writeTransactionVoid(s -> {
                assertTrue(LedgerPersistence.claimFlush(s, "next"));
                throw new IllegalStateException("interrupted");
            }));
            pool.writeTransactionVoid(s -> assertTrue(LedgerPersistence.claimFlush(s, "next")));
        }
    }

    @Test
    void backlogAdmitsExactlyOneWholeTransferBeforeRejecting(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coins = config.currencies().require(CurrencyId.COINS);
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        var first = LedgerTransfer.pay(UUID.randomUUID(), "review", alice, bob, coins, 5000L, 0L, "accepted");
        var second = LedgerTransfer.pay(UUID.randomUUID(), "review", alice, bob, coins, 1000L, 0L, "busy");
        try (var io = new BackgroundIoExecutor("ledger-capacity", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("pressure.db"), "test"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, e -> { throw new AssertionError(e); })) {
                var started = new java.util.concurrent.CompletableFuture<Void>();
                var release = new java.util.concurrent.CompletableFuture<Void>();
                io.execute(() -> {
                    started.complete(null);
                    release.join();
                });
                try {
                    started.get(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 65535; i++) ledger.togglePayBlocked(alice, "Alice");
                    assertTrue(ledger.executeAtomic(first).isCommitted());
                assertTrue(assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(first)).idempotentReplay());
                assertTrue(ledger.isPayBlocked(alice));
                assertThrows(java.util.concurrent.RejectedExecutionException.class,
                        () -> ledger.togglePayBlocked(alice, "Alice"));
                assertTrue(ledger.isPayBlocked(alice));
                    assertEquals(EconomyError.STORAGE_BUSY,
                            assertInstanceOf(TransferResult.Rejected.class, ledger.executeAtomic(second)).error());
                    assertEquals(5000, ledger.balanceMinor(AccountId.player(alice), CurrencyId.COINS));
                    assertEquals(15000, ledger.balanceMinor(AccountId.player(bob), CurrencyId.COINS));
                } finally {
                    release.complete(null);
                }
            }
            try (var recovered = new MemoryBackedLedger(config::currencies, pool, io, e -> { throw new AssertionError(e); })) {
                assertEquals(5000, recovered.balanceMinor(AccountId.player(alice), CurrencyId.COINS));
                assertEquals(15000, recovered.balanceMinor(AccountId.player(bob), CurrencyId.COINS));
                assertTrue(assertInstanceOf(TransferResult.Committed.class, recovered.executeAtomic(first)).idempotentReplay());
                assertEquals(1, recovered.reports().playerHistory(alice, 1, 10).get(5, TimeUnit.SECONDS).size());
                assertTrue(recovered.executeAtomic(second).isCommitted());
            }
        }
    }
}

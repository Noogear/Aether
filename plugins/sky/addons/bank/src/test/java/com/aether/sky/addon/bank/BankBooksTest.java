package com.aether.sky.addon.bank;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy.Decision;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService.TemplateRank;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static com.aether.sky.addon.bank.BankFixtures.handle;
import static com.aether.sky.addon.bank.BankFixtures.proxy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BankBooksTest {
    @Test
    void pendingOwnerPermissionNeverDivertsRevenueOrVisitorFees(@TempDir Path dir) {
        var coin = CurrencyId.COINS;
        var currencies = new CurrencyRegistry(List.of(new CurrencySpec(coin, Component.text("coins"), "$", 0,
                new CurrencySpec.Rules(0, 1000, true, true, 0, true))));
        var payout = new CompletableFuture<LedgerTransfer>();
        var ledger = proxy(EconomyLedgerService.class, (p, method, args) -> switch (method.getName()) {
            case "currencies" -> currencies;
            case "balanceMinor" -> 90L;
            case "submit" -> {
                var tx = (LedgerTransfer) args[0];
                payout.complete(tx);
                yield CompletableFuture.completedFuture(new TransferResult.Committed(tx.txId(), Map.of(), false, Map.of()));
            }
            default -> throw new AssertionError(method);
        });
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7);
        var modifiers = proxy(IslandModifierService.class, (p, method, args) -> args[2]);
        var sky = proxy(SkyService.class, (p, method, args) -> switch (method.getName()) {
            case "currency" -> coin;
            case "island" -> island;
            case "trusted" -> true;
            case "modifiers" -> modifiers;
            default -> throw new AssertionError(method);
        });
        var config = new BankConfig(100, 50, 0, Object2LongMaps.emptyMap(), 500_000, 0, new BankConfig.Interest(0, 0, 0, false, 0, 24, 0), new BankConfig.Upkeep(0, 0), BankConfig.Policy.DEFAULT);
        var permission = new AtomicReference<CompletableFuture<Boolean>>();
        try (var io = new BackgroundIoExecutor("vip", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("vip.db"), "bank"), io);
             var books = new BankBooks(handle(pool), Object2LongMaps::emptyMap, io)) {
            var bank = new Treasury(io, sky, ledger, owner -> {
                assertEquals(island.owner(), owner);
                return java.util.Objects.requireNonNull(permission.get());
            }, books, () -> config);
            bank.ready = true;
            var ctx = new LedgerRoutingPolicy.Context(UUID.randomUUID(), TxChannel.MINION, "test", "test");
            var actor = UUID.randomUUID();
            var fits = new LedgerRoutingPolicy.RoutingRequest(ctx, actor, actor, island.id(), coin, 20);
            var extra = new LedgerRoutingPolicy.RoutingRequest(ctx, actor, actor, island.id(), coin, 100);
            Decision.Allow plan = (Decision.Allow) bank.planIncome(fits, ledger);
            assertEquals(10L, plan.legs().getLast().deltaMinor());
            assertThrows(SkyProblem.class, () -> bank.liquidation(island));
            plan.onCommitted().run();
            permission.set(new CompletableFuture<>());
            assertEquals(EconomyError.STORAGE_BUSY, ((Decision.Deny) bank.planIncome(extra, ledger)).error());
            var fee = new IslandBankService.VisitorFee(UUID.randomUUID(), actor, coin, 50, 50);
            var pending = bank.creditPrepaid(island, fee);
            assertFalse(pending.isDone());
            assertFalse(payout.isDone());
            permission.get().complete(true);
            pending.join();
            assertEquals(AccountId.island(island.id()), payout.resultNow().legs().getLast().account());
            assertEquals(50L, payout.resultNow().legs().getLast().deltaMinor());
            var approved = (Decision.Allow) bank.planIncome(extra, ledger);
            assertEquals(50L, approved.legs().getLast().deltaMinor());
            approved.onRejected().run();
            permission.set(CompletableFuture.completedFuture(false));
            var overflow = ((Decision.Allow) bank.planIncome(extra, ledger)).legs().getLast();
            assertEquals(AccountId.player(island.owner()), overflow.account());
            assertEquals(40L, overflow.deltaMinor());
            permission.set(CompletableFuture.failedFuture(new IllegalStateException()));
            assertEquals(EconomyError.STORAGE_BUSY, ((Decision.Deny) bank.planIncome(extra, ledger)).error());
            assertTrue(bank.creditPrepaid(island, fee).isCompletedExceptionally());
        }
    }

    @Test
    void proportionalSharesConserveMinorUnitsAndRejectZeroWeights() {
        long[] result = MoneyMath128.splitProportional(Long.MAX_VALUE, new long[]{Long.MAX_VALUE, Long.MAX_VALUE});
        assertEquals(2, result.length);
        assertEquals(Long.MAX_VALUE, Math.addExact(result[0], result[1]));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.splitProportional(1L, new long[]{0L, 0L}));
        assertEquals(50L, MoneyMath128.multiplyPpm(1000L, 50_000L, MoneyMath128.Rounding.FLOOR));
    }

    @Test
    void latePreviousDayCommitDoesNotRevertOrWipeNextDayQuota(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("bank-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("bank.db"), "bank"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            var handle = handle(pool);
            var books = new BankBooks(handle, () -> Object2LongMaps.singleton("default", 1000L),
                    io);
            books.markSettledDay(9L).join();
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE sky_bank_state RENAME TO offline_state"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> books.markSettledDay(10L).join());
            assertEquals(9L, books.lastSettledDay());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE offline_state RENAME TO sky_bank_state"));
            books.markSettledDay(10L).join();
            assertEquals(10L, books.lastSettledDay());
            UUID islandId = UUID.randomUUID(), actor = UUID.randomUUID();
            pool.writeTransactionVoid(s -> s.update("INSERT INTO sky_islands VALUES(?)", p -> p.setString(1, islandId.toString())));
            var day9 = books.reserve(islandId, actor, new TemplateRank("default", 0), 200L, 9L);
            var day10 = books.reserve(islandId, actor, new TemplateRank("default", 0), 150L, 10L);
            assertNotNull(day9);
            assertNotNull(day10);
            assertEquals(10L, books.snapshot(islandId, actor).day());
            UUID charge = UUID.randomUUID();
            books.release(islandId, actor, day10);
            var chargeRes = java.util.Objects.requireNonNull(books.reserve(islandId, actor, new TemplateRank("default", 0), 50L, 10L));
            books.mutate(islandId, actor, m -> m.charge(charge, chargeRes, false, true));
            var withdrawRes = java.util.Objects.requireNonNull(books.reserve(islandId, actor, new TemplateRank("default", 0), 100L, 10L));
            books.mutate(islandId, actor, m -> m.commitWithdrawal(withdrawRes, 100L, 0L));
            books.mutate(islandId, actor, m -> m.commitWithdrawal(day9, 200L, 50L));
            assertEquals(10L, books.snapshot(islandId, actor).day());
            assertEquals(150L, books.snapshot(islandId, actor).spent());
            assertEquals(50L, books.snapshot(islandId, actor).contribution());

            books.mutate(islandId, actor, m -> m.recordDeposit(Long.MAX_VALUE));
            assertEquals(Long.MAX_VALUE, books.snapshot(islandId, actor).contribution());
            books.refund(islandId, actor, UUID.randomUUID(), 50L);
            assertEquals(150L, books.snapshot(islandId, actor).spent());
            books.refund(islandId, actor, charge, 50L);
            books.refund(islandId, actor, charge, 50L);
            assertEquals(Long.MAX_VALUE, books.snapshot(islandId, actor).contribution());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE sky_bank_members RENAME TO unavailable"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> books.flush().join());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE unavailable RENAME TO sky_bank_members"));
            assertEquals(1, books.flush().join());
            assertEquals(0, books.flush().join());
            java.util.function.Supplier<BankBooks> open = () -> new BankBooks(handle, () -> Object2LongMaps.singleton("default", 1000L),
                    io);
            var copy = open.get();
            copy.refund(islandId, actor, charge, 50L);
            assertEquals(100L, copy.snapshot(islandId, actor).spent());
            assertEquals(100L, books.snapshot(islandId, actor).spent());
            books.mutate(islandId, actor, m -> m.deductContribution(10L));
            assertEquals(Long.MAX_VALUE - 10L, books.snapshot(islandId, actor).contribution());

            var writer1 = io.run(() -> {
                for (int i = 0; i < 100; i++) {
                    var r = java.util.Objects.requireNonNull(books.reserve(islandId, actor, new TemplateRank("default", 0), 1L, 10L));
                    books.mutate(islandId, actor, m -> m.commitWithdrawal(r, 1, 0));
                }
            });
            var writer2 = io.run(() -> {
                for (int i = 0; i < 100; i++) {
                    var r = java.util.Objects.requireNonNull(books.reserve(islandId, actor, new TemplateRank("default", 0), 2L, 10L));
                    books.mutate(islandId, actor, m -> m.commitWithdrawal(r, 2, 0));
                }
            });
            var flushing = books.flush();
            CompletableFuture.allOf(writer1, writer2, flushing).join();
            books.flush().join();
            assertEquals(400L, books.snapshot(islandId, actor).spent());
            assertEquals(400L, open.get().snapshot(islandId, actor).spent());
        }
    }

    @Test
    void interruptedLedgerCommitRecoversOnceAndCannotRefundAnotherCharge(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("posting", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("intent.db"), "bank"), io)) {
            var handle = handle(pool);
            var island = UUID.randomUUID();
            var actor = UUID.randomUUID();
            var tx = UUID.randomUUID();
            var coin = CurrencyId.COINS;
            var treasury = new TransferResult.BalanceKey(AccountId.island(island), coin);
            var player = new TransferResult.BalanceKey(AccountId.player(actor), coin);
            var sink = new TransferResult.BalanceKey(AccountId.SYSTEM_SINK, coin);
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO sky_islands VALUES(?)", p -> p.setString(1, island.toString()));
            });
            java.util.function.Supplier<BankBooks> restart = () -> {
                var books = new BankBooks(handle, () -> Object2LongMaps.singleton("default", 1000L),
                        io);
                pool.read(books.postings::load);
                return books;
            };
            var initial = restart.get();
            var reserved = java.util.Objects.requireNonNull(initial.reserve(island, actor, 70L, 10L, 100L, true));
            pool.writeTransactionVoid(s -> s.execute("CREATE TRIGGER abort_prepare BEFORE INSERT ON sky_bank_pending "
                    + "BEGIN SELECT RAISE(ABORT,'unavailable'); END"));
            assertThrows(com.aether.core.db.UncheckedSqlException.class, () ->
                    initial.prepareIntent(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertFalse(initial.postings.unsettled(island));
            pool.writeTransactionVoid(s -> s.execute("DROP TRIGGER abort_prepare"));
            assertTrue(initial.prepareIntent(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertFalse(initial.prepareIntent(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertThrows(IllegalArgumentException.class, () ->
                    initial.prepareIntent(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 71L, reserved));
            var receipt = new TransferResult.Committed(tx, Map.of(), true, Map.of(treasury, -70L, player, 70L));
            var interrupted = restart.get();
            assertFalse(interrupted.prepareIntent(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertThrows(IllegalArgumentException.class, () ->
                    interrupted.prepareIntent(tx, island, actor, coin, BankPostings.Kind.EXPENSE, 70L, reserved));
            assertThrows(IllegalStateException.class, () -> interrupted.complete(tx, new TransferResult.Committed(
                    tx, Map.of(), true, Map.of(treasury, -70L, sink, 70L))));
            interrupted.complete(tx, receipt);
            pool.writeTransactionVoid(s -> s.execute("CREATE TRIGGER abort_post BEFORE DELETE ON sky_bank_pending "
                    + "BEGIN SELECT RAISE(ABORT,'simulated crash'); END"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> interrupted.flush().join());
            pool.writeTransactionVoid(s -> s.execute("DROP TRIGGER abort_post"));
            var books = restart.get();
            assertEquals(0, books.snapshot(island, actor).spent());
            books.complete(tx, receipt);
            books.complete(tx, receipt);
            books.flush().join();
            assertEquals(70L, books.snapshot(island, actor).spent());
            assertEquals(-70L, books.snapshot(island, actor).contribution());
            var expense = UUID.randomUUID();
            var expRes = java.util.Objects.requireNonNull(books.reserve(island, actor, new TemplateRank("default", 0), 20L, 10L));
            books.prepareIntent(expense, island, actor, coin, BankPostings.Kind.EXPENSE, 20L, expRes);
            assertTrue(books.postings.pendingExpense(expense, island, actor, coin, 20L));
            assertThrows(IllegalArgumentException.class,
                    () -> books.postings.pendingExpense(expense, island, UUID.randomUUID(), coin, 20L));
            var dust = CurrencyId.of("stardust");
            var other = new TransferResult.BalanceKey(AccountId.player(actor), dust);
            var dustSink = new TransferResult.BalanceKey(AccountId.SYSTEM_SINK, dust);
            var recovered = restart.get();
            assertThrows(IllegalStateException.class, () -> recovered.complete(expense, new TransferResult.Committed(
                    expense, Map.of(), true, Map.of(treasury, -20L, sink, 21L, other, -7L, dustSink, 6L))));
            assertThrows(IllegalStateException.class, () -> recovered.complete(expense, new TransferResult.Committed(
                    expense, Map.of(), true, Map.of(treasury, -20L, sink, 20L, dustSink, 7L,
                    new TransferResult.BalanceKey(AccountId.island(island), dust), -7L))));
            var mixed = new TransferResult.Committed(expense, Map.of(), true,
                    Map.of(treasury, -20L, sink, 20L, other, -7L, dustSink, 7L));
            recovered.complete(expense, mixed);
            recovered.complete(expense, mixed);
            recovered.flush().join();
            var finalBooks = restart.get();
            finalBooks.complete(tx, receipt);
            finalBooks.refund(island, actor, tx, 70L);
            assertEquals(90L, finalBooks.snapshot(island, actor).spent());
            finalBooks.refund(island, actor, expense, 20L);
            finalBooks.refund(island, actor, expense, 20L);
            assertEquals(70L, finalBooks.snapshot(island, actor).spent());
            assertEquals(-70L, finalBooks.snapshot(island, actor).contribution());
        }
    }

    @Test
    void restoringIslandTablesNeverRollsBackLedgerQuotasOrSettlement(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("archive", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("archive.db"), "bank"), io)) {
            var handle = handle(pool);
            var island = UUID.randomUUID();
            var actor = UUID.randomUUID();
            var backup = new java.io.ByteArrayOutputStream();
            var tables = List.of("sky_islands");
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO sky_islands VALUES(?)", p -> p.setString(1, island.toString()));
            });
            java.util.function.Supplier<BankBooks> open = () -> new BankBooks(handle, () -> Object2LongMaps.singleton("default", 100L),
                    io);
            var charge = UUID.randomUUID();
            try (var books = open.get()) {
                books.mutate(island, actor, m -> m.recordDeposit(500));
                books.flush().join();
                pool.writeTransactionVoid(s -> s.exportTables(tables, backup));
                var wRes = java.util.Objects.requireNonNull(books.reserve(island, actor, 70, 10, 100L, true));
                books.mutate(island, actor, m -> m.charge(UUID.randomUUID(), wRes, false, false));
                var eRes = java.util.Objects.requireNonNull(books.reserve(island, actor, new TemplateRank("default", 0), 10, 10));
                books.mutate(island, actor, m -> m.charge(charge, eRes, false, true));
                books.markSettledDay(10).join();
            }
            for (int attempt = 0; attempt < 2; attempt++) {
                pool.writeTransactionVoid(s -> s.restoreTables(tables, new java.io.ByteArrayInputStream(backup.toByteArray())));
                try (var restored = open.get()) {
                    assertEquals(430, restored.snapshot(island, actor).contribution());
                    assertEquals(10, restored.lastSettledDay());
                    assertEquals(attempt == 0 ? 80L : 70L, restored.snapshot(island, actor).spent());
                    assertNull(restored.reserve(island, actor, 31, 10, 100, true));
                    assertNotNull(restored.reserve(island, actor, new TemplateRank("default", 0), 90, 10));
                    restored.refund(island, actor, charge, 10);
                    assertEquals(70, restored.snapshot(island, actor).spent());
                    assertNotNull(restored.reserve(island, actor, new TemplateRank("default", 0), 100, 11));
                }
            }
        }
    }

    @Test
    void customTemplatesInheritDailyBudgetsByPriorityTier(@TempDir Path dir) {
        var budgets = new Object2LongOpenHashMap<>(Map.of("owner", Long.MAX_VALUE, "manager", 200_000L, "member", 10_000L, "default", 0L));
        assertEquals(Long.MAX_VALUE, BankConfig.resolveDailyLimit(budgets, new TemplateRank("owner", 1000)));
        assertEquals(200_000L, BankConfig.resolveDailyLimit(budgets, new TemplateRank("manager", 500)));
        assertEquals(10_000L, BankConfig.resolveDailyLimit(budgets, new TemplateRank("member", 100)));
        assertEquals(200_000L, BankConfig.resolveDailyLimit(budgets, new TemplateRank("treasurer", 600)));
        assertEquals(10_000L, BankConfig.resolveDailyLimit(budgets, new TemplateRank("artisan", 150)));
        assertEquals(0L, BankConfig.resolveDailyLimit(budgets, new TemplateRank("coop", 10)));
        assertEquals(0L, BankConfig.resolveDailyLimit(budgets, new TemplateRank("builder", 50)));
        assertEquals(0L, BankConfig.resolveDailyLimit(budgets, TemplateRank.VISITOR));

        var withExplicitCustom = new Object2LongOpenHashMap<>(Map.of("manager", 200_000L, "member", 10_000L, "treasurer", 500_000L, "default", 0L));
        assertEquals(500_000L, BankConfig.resolveDailyLimit(withExplicitCustom, new TemplateRank("treasurer", 50)));

        try (var io = new BackgroundIoExecutor("bank-custom-template", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("custom.db"), "bank"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            var handle = handle(pool);
            UUID islandId = UUID.randomUUID(), artisan = UUID.randomUUID(), coop = UUID.randomUUID(), treasurer = UUID.randomUUID();
            var books = new BankBooks(handle, () -> budgets, io);
            assertNull(books.reserve(islandId, coop, new TemplateRank("coop", 10), 1L, 1L));
            assertNotNull(books.reserve(islandId, artisan, new TemplateRank("artisan", 150), 10_000L, 1L));
            assertNull(books.reserve(islandId, artisan, new TemplateRank("artisan", 150), 1L, 1L));
            assertNotNull(books.reserve(islandId, treasurer, new TemplateRank("treasurer", 600), 200_000L, 1L));
            assertNull(books.reserve(islandId, treasurer, new TemplateRank("treasurer", 600), 1L, 1L));
        }
    }

    @Test
    void cancellationCannotReleaseTheWriterAndShutdownDrainsNewerDeposits(@TempDir Path dir) throws Exception {
        try (var io = new BackgroundIoExecutor("book-order", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("bank.db"), "bank"), io)) {
            var db = handle(pool);
            UUID island = UUID.randomUUID(), player = UUID.randomUUID();
            var started = new CompletableFuture<Void>();
            var release = new CompletableFuture<Void>();
            var books = new BankBooks(db, Object2LongMaps::emptyMap, io);
            var first = books.flush(() -> {
                started.complete(null);
                release.join();
                books.mutate(island, player, m -> m.recordDeposit(10));
            });
            try {
                started.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(first.cancel(false));
                var second = books.flush(() -> books.mutate(island, player, m -> m.recordDeposit(20)));
                assertFalse(second.isDone());
            } finally {
                release.complete(null);
                books.close();
            }
            assertTrue(books.flush().isCompletedExceptionally());
            try (var reopened = new BankBooks(db, Object2LongMaps::emptyMap, io)) {
                assertEquals(30, reopened.snapshot(island, player).contribution());
            }
        }
    }

    @Test
    void shutdownOnOnlyDatabaseWorkerClaimsQueuedPostingsInOrder(@TempDir Path dir) throws Exception {
        try (var io = new BackgroundIoExecutor("bank-shutdown", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("one.db"), "bank"), io)) {
            var db = handle(pool);
            var island = UUID.randomUUID();
            var player = UUID.randomUUID();
            var books = new BankBooks(db, Object2LongMaps::emptyMap, io);
            io.run(() -> {
                var deposit = books.flush(() -> books.mutate(island, player, m -> m.recordDeposit(35)));
                var failed = books.flush(() -> { throw new IllegalStateException("bad receipt"); });
                var deduction = books.flush(() -> books.mutate(island, player, m -> m.deductContribution(5)));
                books.close();
                assertEquals(1, deposit.resultNow());
                assertTrue(failed.isCompletedExceptionally());
                assertEquals(1, deduction.resultNow());
            }).get(5, java.util.concurrent.TimeUnit.SECONDS);
            try (var reopened = new BankBooks(db, Object2LongMaps::emptyMap, io)) {
                assertEquals(30, reopened.snapshot(island, player).contribution());
            }
        }
    }

    @Test void contributionsOrderByDecreasingNetThenStablePlayerId() {
        var amounts = new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<UUID>();
        var a = new UUID(0, 1);
        var b = new UUID(0, 2);
        var c = new UUID(0, 3);
        amounts.put(c, 35L);
        amounts.put(a, -50L);
        amounts.put(b, 35L);
        assertEquals(List.of(b, c, a), BankViews.ordered(amounts).stream().map(row -> row.getKey()).toList());
    }
}

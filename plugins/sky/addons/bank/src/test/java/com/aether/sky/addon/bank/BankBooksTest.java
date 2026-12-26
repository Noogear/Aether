package com.aether.sky.addon.bank;

import net.kyori.adventure.text.Component;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerRoutingPolicy.Decision;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BankBooksTest {
    private static SharedDatabaseRegistry.Handle handle(DatabasePool pool) {
        return new SharedDatabaseRegistry.Handle() {
            @Override public DatabasePool pool() { return pool; }
            @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
            @Override public String table(String logicalName) { return logicalName; }
        };
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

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
            case "modifiers" -> modifiers;
            default -> throw new AssertionError(method);
        });
        var config = new BankBooks.BankConfig(100, 50, 0, Map.of(), 500_000, 0, new BankBooks.Interest(0, 0, 0), 0);
        var permission = new AtomicReference<CompletableFuture<Boolean>>();
        try (var io = new BackgroundIoExecutor("vip", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("vip.db"), "bank"), io);
             var books = new BankBooks(handle(pool), Map::of, (i, u) -> "member", (i, u) -> 100, io)) {
            var bank = new Treasury(io, sky, ledger, owner -> {
                assertEquals(island.owner(), owner);
                return java.util.Objects.requireNonNull(permission.get());
            }, books, () -> config);
            var ctx = new LedgerRoutingPolicy.Context(UUID.randomUUID(), TxChannel.MINION, "test", "test");
            var actor = UUID.randomUUID();
            var fits = new LedgerRoutingPolicy.RoutingRequest(ctx, actor, actor, island.id(), coin, 20);
            var extra = new LedgerRoutingPolicy.RoutingRequest(ctx, actor, actor, island.id(), coin, 100);
            assertEquals(10L, ((Decision.Allow) bank.planIncome(fits, ledger)).legs().getLast().deltaMinor());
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
            assertEquals(50L, ((Decision.Allow) bank.planIncome(extra, ledger)).legs().getLast().deltaMinor());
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
            var books = new BankBooks(handle, () -> java.util.Map.of("default", 1000L),
                    (island, player) -> "default", (island, player) -> 0,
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
            var member = books.get(islandId, actor);
            BankBooks.Reservation day9 = member.reserve(200L, 9L);
            BankBooks.Reservation day10 = member.reserve(150L, 10L);
            assertEquals(10L, member.currentDay());
            UUID charge = UUID.randomUUID();
            member.release(day10);
            member.charge(charge, member.reserve(50L, 10L), false, true);
            member.commitWithdrawal(member.reserve(100L, 10L), 100L, 0L);
            member.commitWithdrawal(day9, 200L, 50L);
            assertEquals(10L, member.currentDay());
            assertEquals(150L, member.currentSpent());
            assertEquals(50L, member.contribution());

            member.recordDeposit(Long.MAX_VALUE);
            assertEquals(Long.MAX_VALUE, member.contribution());
            member.refund(UUID.randomUUID(), 50L);
            assertEquals(150L, member.currentSpent());
            member.refund(charge, 50L);
            member.refund(charge, 50L);
            assertEquals(Long.MAX_VALUE, member.contribution());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE sky_bank_members RENAME TO unavailable"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> books.flush().join());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE unavailable RENAME TO sky_bank_members"));
            assertEquals(1, books.flush().join());
            assertEquals(0, books.flush().join());
            java.util.function.Supplier<BankBooks> open = () -> new BankBooks(handle, () -> java.util.Map.of("default", 1000L),
                    (island, player) -> "default", (island, player) -> 0,
                    io);
            var copy = open.get();
            copy.get(islandId, actor).refund(charge, 50L);
            assertEquals(100L, copy.get(islandId, actor).currentSpent());
            assertEquals(100L, member.currentSpent());
            member.deductContribution(10L);
            assertEquals(Long.MAX_VALUE - 10L, member.contribution());

            var writer1 = io.run(() -> {
                for (int i = 0; i < 100; i++) member.commitWithdrawal(member.reserve(1L, 10L), 1, 0);
            });
            var writer2 = io.run(() -> {
                for (int i = 0; i < 100; i++) member.commitWithdrawal(member.reserve(2L, 10L), 2, 0);
            });
            var flushing = books.flush();
            java.util.concurrent.CompletableFuture.allOf(writer1, writer2, flushing).join();
            books.flush().join();
            assertEquals(400L, member.currentSpent());
            assertEquals(400L, open.get().get(islandId, actor).currentSpent());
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
                var books = new BankBooks(handle, () -> java.util.Map.of("default", 1000L),
                        (i, a) -> "default", (i, a) -> 0, io);
                pool.read(books.postings::load);
                return books;
            };
            var initial = restart.get();
            var reserved = initial.get(island, actor).reserve(70L, 10L);
            pool.writeTransactionVoid(s -> s.execute("CREATE TRIGGER abort_prepare BEFORE INSERT ON sky_bank_pending "
                    + "BEGIN SELECT RAISE(ABORT,'unavailable'); END"));
            assertThrows(com.aether.core.db.UncheckedSqlException.class, () ->
                    initial.postings.prepare(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertFalse(initial.postings.hasPending());
            pool.writeTransactionVoid(s -> s.execute("DROP TRIGGER abort_prepare"));
            assertTrue(initial.postings.prepare(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertFalse(initial.postings.prepare(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertThrows(IllegalArgumentException.class, () ->
                    initial.postings.prepare(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 71L, reserved));
            var receipt = new TransferResult.Committed(tx, java.util.Map.of(), true,
                    java.util.Map.of(treasury, -70L, player, 70L));
            var interrupted = restart.get();
            assertFalse(interrupted.postings.prepare(tx, island, actor, coin, BankPostings.Kind.WITHDRAW, 70L, reserved));
            assertThrows(IllegalArgumentException.class, () ->
                    interrupted.postings.prepare(tx, island, actor, coin, BankPostings.Kind.EXPENSE, 70L, reserved));
            assertThrows(IllegalStateException.class, () -> interrupted.complete(tx, new TransferResult.Committed(
                    tx, java.util.Map.of(), true, java.util.Map.of(treasury, -70L, sink, 70L))));
            interrupted.complete(tx, receipt);
            pool.writeTransactionVoid(s -> s.execute("CREATE TRIGGER abort_post BEFORE DELETE ON sky_bank_pending "
                    + "BEGIN SELECT RAISE(ABORT,'simulated crash'); END"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> interrupted.flush().join());
            pool.writeTransactionVoid(s -> s.execute("DROP TRIGGER abort_post"));
            var books = restart.get();
            var member = books.get(island, actor);
            assertEquals(0, member.currentSpent());
            books.complete(tx, receipt);
            books.complete(tx, receipt);
            books.flush().join();
            assertEquals(70L, member.currentSpent());
            assertEquals(-70L, member.contribution());
            var expense = UUID.randomUUID();
            books.postings.prepare(expense, island, actor, coin, BankPostings.Kind.EXPENSE, 20L, member.reserve(20L, 10L));
            assertTrue(books.postings.pendingExpense(expense, island, actor, coin, 20L));
            assertThrows(IllegalArgumentException.class,
                    () -> books.postings.pendingExpense(expense, island, UUID.randomUUID(), coin, 20L));
            books.complete(expense, new TransferResult.Committed(expense, java.util.Map.of(), false,
                    java.util.Map.of(treasury, -20L, sink, 20L)));
            books.flush().join();
            var finalBooks = restart.get();
            finalBooks.complete(tx, receipt);
            var restored = finalBooks.get(island, actor);
            restored.refund(tx, 70L);
            assertEquals(90L, restored.currentSpent());
            restored.refund(expense, 20L);
            restored.refund(expense, 20L);
            assertEquals(70L, restored.currentSpent());
            assertEquals(-70L, restored.contribution());
        }
    }

    @Test
    void restoringIslandTablesNeverRollsBackLedgerQuotasOrSettlement(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("archive", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("archive.db"), "bank"), io)) {
            var handle = new SharedDatabaseRegistry.Handle() {
                @Override public DatabasePool pool() { return pool; }
                @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) {
                    throw new AssertionError("Financial state must not be part of an island archive");
                }
                @Override public String table(String key) { return key; }
            };
            var island = UUID.randomUUID();
            var actor = UUID.randomUUID();
            var backup = new java.io.ByteArrayOutputStream();
            var tables = List.of("sky_islands");
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO sky_islands VALUES(?)", p -> p.setString(1, island.toString()));
            });
            java.util.function.Supplier<BankBooks> open = () -> new BankBooks(handle, () -> java.util.Map.of("default", 100L),
                    (i, a) -> "default", (i, a) -> 0, io);
            var charge = UUID.randomUUID();
            try (var books = open.get()) {
                var member = books.get(island, actor);
                member.recordDeposit(500);
                books.flush().join();
                pool.writeTransactionVoid(s -> s.exportTables(tables, backup));
                member.charge(UUID.randomUUID(), member.reserve(70, 10), false, false);
                member.charge(charge, member.reserve(10, 10), false, true);
                books.markSettledDay(10).join();
            }
            for (int attempt = 0; attempt < 2; attempt++) {
                pool.writeTransactionVoid(s -> s.restoreTables(tables, new java.io.ByteArrayInputStream(backup.toByteArray())));
                try (var restored = open.get()) {
                    var member = restored.get(island, actor);
                    assertEquals(430, member.contribution());
                    assertEquals(10, restored.lastSettledDay());
                    assertEquals(attempt == 0 ? 80L : 70L, member.currentSpent());
                    assertNull(member.reserve(100, 10));
                    member.refund(charge, 10);
                    assertEquals(70, member.currentSpent());
                    assertNotNull(member.reserve(100, 11));
                }
            }
        }
    }

    @Test
    void customRolesInheritDailyBudgetsByPriorityTier(@TempDir Path dir) {
        var budgets = java.util.Map.of("owner", Long.MAX_VALUE, "manager", 200_000L, "member", 10_000L, "default", 0L);
        assertEquals(Long.MAX_VALUE, BankBooks.resolveDailyLimit(budgets, "owner", 1000));
        assertEquals(200_000L, BankBooks.resolveDailyLimit(budgets, "manager", 500));
        assertEquals(10_000L, BankBooks.resolveDailyLimit(budgets, "member", 100));
        assertEquals(200_000L, BankBooks.resolveDailyLimit(budgets, "treasurer", 600));
        assertEquals(10_000L, BankBooks.resolveDailyLimit(budgets, "artisan", 150));
        assertEquals(0L, BankBooks.resolveDailyLimit(budgets, "coop", 10));
        assertEquals(0L, BankBooks.resolveDailyLimit(budgets, "builder", 50));
        assertEquals(0L, BankBooks.resolveDailyLimit(budgets, "visitor", 0));

        var withExplicitCustom = java.util.Map.of("manager", 200_000L, "member", 10_000L, "treasurer", 500_000L, "default", 0L);
        assertEquals(500_000L, BankBooks.resolveDailyLimit(withExplicitCustom, "treasurer", 50));

        try (var io = new BackgroundIoExecutor("bank-custom-role", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("custom.db"), "bank"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            var handle = handle(pool);
            UUID islandId = UUID.randomUUID(), artisan = UUID.randomUUID(), coop = UUID.randomUUID(), treasurer = UUID.randomUUID();
            var books = new BankBooks(handle, () -> budgets,
                    (i, p) -> p.equals(treasurer) ? "treasurer" : p.equals(coop) ? "coop" : "artisan",
                    (i, p) -> p.equals(treasurer) ? 600 : p.equals(coop) ? 10 : 150,
                    io);
            assertNull(books.get(islandId, coop).reserve(1L, 1L));
            assertNotNull(books.get(islandId, artisan).reserve(10_000L, 1L));
            assertNull(books.get(islandId, artisan).reserve(1L, 1L));
            assertNotNull(books.get(islandId, treasurer).reserve(200_000L, 1L));
            assertNull(books.get(islandId, treasurer).reserve(1L, 1L));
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
            var books = new BankBooks(db, Map::of, (i, p) -> "member", (i, p) -> 0, io);
            var member = books.get(island, player);
            var first = books.flush(() -> {
                started.complete(null);
                release.join();
                member.recordDeposit(10);
            });
            try {
                started.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(first.cancel(false));
                var second = books.flush(() -> member.recordDeposit(20));
                assertFalse(second.isDone());
            } finally {
                release.complete(null);
                books.close();
            }
            assertTrue(books.flush().isCompletedExceptionally());
            try (var reopened = new BankBooks(db, Map::of, (i, p) -> "member", (i, p) -> 0, io)) {
                assertEquals(30, reopened.get(island, player).contribution());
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
            var books = new BankBooks(db, Map::of, (i, p) -> "member", (i, p) -> 0, io);
            var member = books.get(island, player);
            io.run(() -> {
                var deposit = books.flush(() -> member.recordDeposit(35));
                var failed = books.flush(() -> { throw new IllegalStateException("bad receipt"); });
                var deduction = books.flush(() -> member.deductContribution(5));
                books.close();
                assertEquals(1, deposit.resultNow());
                assertTrue(failed.isCompletedExceptionally());
                assertEquals(1, deduction.resultNow());
            }).get(5, java.util.concurrent.TimeUnit.SECONDS);
            try (var reopened = new BankBooks(db, Map::of, (i, p) -> "member", (i, p) -> 0, io)) {
                assertEquals(30, reopened.get(island, player).contribution());
            }
        }
    }
}

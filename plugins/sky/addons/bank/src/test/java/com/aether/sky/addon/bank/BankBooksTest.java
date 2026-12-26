package com.aether.sky.addon.bank;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.MoneyMath128;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BankBooksTest {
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
            var handle = new SharedDatabaseRegistry.Handle() {
                @Override public DatabasePool pool() { return pool; }
                @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
                @Override public String table(String logicalName) { return logicalName; }
            };
            var books = new BankBooks(handle, () -> java.util.Map.of("default", 1000L),
                    (island, player) -> "default", (island, player) -> 0,
                    io, org.slf4j.LoggerFactory.getLogger(BankBooksTest.class));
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
            member.commitWithdrawal(day10, 150L, 0L);
            member.commitWithdrawal(day9, 200L, 50L);
            assertEquals(10L, member.currentDay());
            assertEquals(150L, member.currentSpent());
            assertEquals(50L, member.contribution());

            member.recordDeposit(Long.MAX_VALUE);
            assertEquals(Long.MAX_VALUE, member.contribution());
            UUID refund = UUID.randomUUID();
            member.refund(refund, 50L, 10L);
            member.refund(refund, 50L, 10L);
            assertEquals(Long.MAX_VALUE, member.contribution());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE sky_bank_members RENAME TO unavailable"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> books.flush().join());
            pool.writeTransactionVoid(s -> s.execute("ALTER TABLE unavailable RENAME TO sky_bank_members"));
            assertEquals(1, books.flush().join());
            assertEquals(0, books.flush().join());
            var copy = new BankBooks(handle, () -> java.util.Map.of("default", 1000L),
                    (island, player) -> "default", (island, player) -> 0,
                    io, org.slf4j.LoggerFactory.getLogger(BankBooksTest.class));
            pool.read(s -> { copy.load(s); return true; });
            copy.get(islandId, actor).refund(refund, 50L, 10L);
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
            pool.read(s -> { copy.load(s); return true; });
            assertEquals(400L, member.currentSpent());
            assertEquals(400L, copy.get(islandId, actor).currentSpent());

            UUID islandA = UUID.randomUUID();
            var mA = books.get(islandA, UUID.randomUUID());
            mA.commitWithdrawal(mA.reserve(100L, 10L), 100L, 25L);
            books.purgeIsland(islandA);
            assertEquals(0L, books.get(islandA, UUID.randomUUID()).contribution());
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
            var handle = new SharedDatabaseRegistry.Handle() {
                @Override public DatabasePool pool() { return pool; }
                @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
                @Override public String table(String logicalName) { return logicalName; }
            };
            UUID islandId = UUID.randomUUID(), artisan = UUID.randomUUID(), coop = UUID.randomUUID(), treasurer = UUID.randomUUID();
            var books = new BankBooks(handle, () -> budgets,
                    (i, p) -> p.equals(treasurer) ? "treasurer" : p.equals(coop) ? "coop" : "artisan",
                    (i, p) -> p.equals(treasurer) ? 600 : p.equals(coop) ? 10 : 150,
                    io, org.slf4j.LoggerFactory.getLogger(BankBooksTest.class));
            assertNull(books.get(islandId, coop).reserve(1L, 1L));
            assertNotNull(books.get(islandId, artisan).reserve(10_000L, 1L));
            assertNull(books.get(islandId, artisan).reserve(1L, 1L));
            assertNotNull(books.get(islandId, treasurer).reserve(200_000L, 1L));
            assertNull(books.get(islandId, treasurer).reserve(1L, 1L));
        }
    }
}

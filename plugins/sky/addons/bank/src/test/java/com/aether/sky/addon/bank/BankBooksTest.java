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
            var noOpSink = new BankBooks.RowSink() {
                @Override public void enqueue(BankBooks.Row row) {}
                @Override public java.util.concurrent.CompletableFuture<Integer> flush() {
                    return java.util.concurrent.CompletableFuture.completedFuture(0);
                }
                @Override public void close() {}
            };
            var books = new BankBooks(handle, () -> java.util.Map.of("default", 1000L),
                    (island, player) -> "default", ignored -> noOpSink, org.slf4j.LoggerFactory.getLogger(BankBooksTest.class));
            var member = books.get(UUID.randomUUID(), UUID.randomUUID());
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
            member.refund(50L, 10L);
            assertEquals(100L, member.contribution() == Long.MAX_VALUE ? 100L : -1L);
            assertEquals(100L, member.currentSpent());
            member.deductContribution(10L);
            assertEquals(Long.MAX_VALUE - 10L, member.contribution());

            UUID islandA = UUID.randomUUID();
            var mA = books.get(islandA, UUID.randomUUID());
            mA.commitWithdrawal(mA.reserve(100L, 10L), 100L, 25L);
            books.purgeIsland(islandA);
            assertEquals(0L, books.get(islandA, UUID.randomUUID()).contribution());
        }
    }
}

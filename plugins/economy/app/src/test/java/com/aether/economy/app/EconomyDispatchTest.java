package com.aether.economy.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.TransferResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class EconomyDispatchTest {
    @Test
    void retiredSenderCannotSuppressPaymentAndReplayOrFailureNeverNotifyTwice() {
        var received = new AtomicInteger();
        var pending = new CompletableFuture<TransferResult>();
        UUID tx = UUID.randomUUID();
        EconomyPlayerCommands.notifyPayee(pending, received::incrementAndGet);
        var sender = pending.thenAccept(result -> fail("retired"));
        sender.cancel(false);
        assertEquals(0, received.get());
        pending.complete(new TransferResult.Committed(tx, Map.of(), false, Map.of()));
        assertEquals(1, received.get());
        EconomyPlayerCommands.notifyPayee(CompletableFuture.completedFuture(
                new TransferResult.Committed(tx, Map.of(), true, Map.of())), received::incrementAndGet);
        EconomyPlayerCommands.notifyPayee(CompletableFuture.completedFuture(
                new TransferResult.Rejected(tx, EconomyError.PAY_BLOCKED, "blocked")), received::incrementAndGet);
        EconomyPlayerCommands.notifyPayee(CompletableFuture.failedFuture(new IllegalStateException()), received::incrementAndGet);
        assertEquals(1, received.get());
    }

    @Test
    void failedColdReadDoesNotPublishZeroAndCanRetry(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var account = AccountId.player(UUID.randomUUID());
        try (var io = new BackgroundIoExecutor("cold-failure", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("cold.db"), "eco"), io)) {
            EconomySchema.initialize(pool);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, e -> { throw new AssertionError(e); })) {
                pool.writeTransactionVoid(s -> s.execute("ALTER TABLE aethereco_accounts RENAME TO unavailable"));
                var failed = ledger.balanceAsync(account, CurrencyId.COINS);
                assertThrows(java.util.concurrent.ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
                pool.writeTransactionVoid(s -> s.execute("ALTER TABLE unavailable RENAME TO aethereco_accounts"));
                assertEquals(10_000L, ledger.balanceAsync(account, CurrencyId.COINS).get(5, TimeUnit.SECONDS));
            }
        }
    }
}

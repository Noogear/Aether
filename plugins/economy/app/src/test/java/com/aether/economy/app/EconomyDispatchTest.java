package com.aether.economy.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.TransferResult;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class EconomyDispatchTest {
    @Test
    void retiredSenderCannotSuppressPaymentAndReplayOrFailureNeverNotifyTwice() {
        var received = new ArrayList<Component>();
        var connected = new AtomicReference<Player>();
        var target = UUID.randomUUID();
        var lookups = new AtomicInteger();
        var server = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (proxy, method, args) -> {
                    assertEquals("getPlayer", method.getName());
                    assertEquals(target, args[0]);
                    lookups.incrementAndGet();
                    return connected.get();
                });
        var receipt = Component.translatable("pay.received");
        var pending = new CompletableFuture<TransferResult>();
        EconomyPlayerCommands.notifyPayee(pending, server, target, receipt);
        var sender = pending.thenAccept(result -> fail("retired"));
        sender.cancel(false);
        assertEquals(0, lookups.get());
        connected.set((Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    assertEquals("sendMessage", method.getName());
                    received.add((Component) args[0]);
                    return null;
                }));
        UUID tx = UUID.randomUUID();
        pending.complete(new TransferResult.Committed(tx, Map.of(), false, Map.of()));
        assertEquals(List.of(receipt), received);
        EconomyPlayerCommands.notifyPayee(CompletableFuture.completedFuture(
                new TransferResult.Committed(tx, Map.of(), true, Map.of())), server, target, receipt);
        EconomyPlayerCommands.notifyPayee(CompletableFuture.completedFuture(
                new TransferResult.Rejected(tx, EconomyError.PAY_BLOCKED, "blocked")), server, target, receipt);
        EconomyPlayerCommands.notifyPayee(CompletableFuture.failedFuture(new IllegalStateException()), server, target, receipt);
        assertEquals(1, lookups.get());
        connected.set(null);
        EconomyPlayerCommands.notifyPayee(CompletableFuture.completedFuture(
                new TransferResult.Committed(UUID.randomUUID(), Map.of(), false, Map.of())), server, target, receipt);
        assertEquals(2, lookups.get());
        assertEquals(List.of(receipt), received);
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

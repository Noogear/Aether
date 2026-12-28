package com.aether.sky.addon.warps;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class WarpPayoutsTest {
    private final Island island = new Island(UUID.randomUUID(), UUID.randomUUID(), "home",
            new Island.Area(0, 0, 32, 3, 31, 80), "base", 1);
    private final WarpPayouts.Payment fee = new WarpPayouts.Payment(UUID.randomUUID(), island.id(), island.owner(),
            UUID.randomUUID(), CurrencyId.COINS, 100L, 100_000, true);
    private final SkyService sky = proxy(SkyService.class, (p, method, args) -> switch (method.getName()) {
        case "ready" -> true;
        case "island" -> island;
        default -> throw new AssertionError(method);
    });
    private CurrencyId bankCurrency = CurrencyId.of("gems");
    private CurrencyRegistry registry = registry(bankCurrency);
    private TransferResult.Committed stored;
    private int attempts;

    private static CurrencyRegistry registry(CurrencyId coin) {
        return new CurrencyRegistry(List.of(new CurrencySpec(coin, Component.text("coins"), "$", 0,
                new CurrencySpec.Rules(0, 10_000L, true, true, 0, true))));
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private EconomyLedgerService economy() {
        return proxy(EconomyLedgerService.class, (p, method, args) -> switch (method.getName()) {
            case "currencies" -> registry;
            case "durableReceipt" -> CompletableFuture.completedFuture(stored);
            case "submit" -> submit((LedgerTransfer) args[0]);
            default -> throw new AssertionError(method);
        });
    }

    private CompletableFuture<TransferResult> submit(LedgerTransfer transfer) {
        assertEquals(fee.tx(), transfer.txId());
        var legs = transfer.legs();
        assertEquals(3, legs.size());
        assertTrue(legs.stream().allMatch(leg -> fee.coin().equals(leg.currency())));
        assertEquals(AccountId.player(fee.owner()), legs.getLast().account());
        assertEquals(90L, legs.getLast().deltaMinor());
        if (++attempts == 1) {
            return CompletableFuture.completedFuture(new TransferResult.Rejected(fee.tx(), EconomyError.STORAGE_BUSY, "busy"));
        }
        assertNull(stored, "The original payout was already durable");
        stored = new TransferResult.Committed(fee.tx(), Map.of(), true, Map.of(
                new BalanceKey(AccountId.SYSTEM_SINK, fee.coin()), -100L,
                new BalanceKey(AccountId.SYSTEM_TAX, fee.coin()), 10L,
                new BalanceKey(AccountId.player(fee.owner()), fee.coin()), 90L));
        return CompletableFuture.failedFuture(new IllegalStateException("Crash after commit"));
    }

    @Test void removedBankKeepsOneTransactionInTheOriginalCurrency(@TempDir Path dir) {
        recover(dir, false);
    }

    @Test void switchedCurrencyDoesNotRerouteAfterWalletReservation(@TempDir Path dir) {
        recover(dir, true);
    }

    private void recover(Path dir, boolean installBank) {
        var log = org.slf4j.LoggerFactory.getLogger(WarpPayoutsTest.class);
        try (var io = new BackgroundIoExecutor("warp-route", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("payment.db"), "warps"), io);
             var root = ComponentContainer.root("test", ex -> { throw new AssertionError(ex); })) {
            var db = WarpStoreTest.handle(pool);
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands(id VARCHAR(36) PRIMARY KEY)"));
            WarpSchema.migrate(db, "sky_warps", "sky_warp_favorites");
            root.register(EconomyLedgerService.class, economy());
            if (installBank) root.register(IslandBankService.class, proxy(IslandBankService.class, (p, method, args) -> {
                if (method.getName().equals("currency")) return bankCurrency;
                throw new AssertionError("Wallet payout routed to the bank");
            }));
            var host = proxy(Plugin.class, (p, m, a) -> null);
            AetherServiceHub.install(host, root);
            try {
                var payouts = new WarpPayouts(sky, db, log);
                payouts.prepare(fee, UUID.randomUUID()).join();
                pool.writeTransactionVoid(s -> payouts.arrived(s, fee));
                payouts.retry().join();
                assertEquals(0, attempts);
                registry = registry(fee.coin());
                payouts.retry().join();
                assertEquals(1, attempts);
                int bank = pool.read(s -> s.queryOne("SELECT pay_bank FROM sky_warp_payouts",
                        SqlSession.ParamBinder.NONE, r -> r.getInt(1)));
                assertEquals(0, bank);
                bankCurrency = fee.coin();
                new WarpPayouts(sky, db, log).retry().join();
                assertNotNull(stored);
                var restored = new WarpPayouts(sky, db, log);
                restored.retry().join();
                restored.retry().join();
                int rows = pool.read(s -> s.queryOne("SELECT COUNT(*) FROM sky_warp_payouts",
                        SqlSession.ParamBinder.NONE, r -> r.getInt(1)));
                assertEquals(0, rows);
                assertEquals(2, attempts);
            } finally {
                AetherServiceHub.uninstall(host);
            }
        }
    }

    @Test void receiptRequiresOriginalAccountsCurrencyAndExactTaxSplit() {
        var deltas = Map.of(new BalanceKey(AccountId.SYSTEM_SINK, fee.coin()), -100L,
                new BalanceKey(AccountId.SYSTEM_TAX, fee.coin()), 10L,
                new BalanceKey(AccountId.island(island.id()), fee.coin()), 80L,
                new BalanceKey(AccountId.player(fee.owner()), fee.coin()), 10L);
        assertTrue(fee.matches(new TransferResult.Committed(fee.tx(), Map.of(), true, deltas)));
        assertFalse(fee.matches(new TransferResult.Committed(UUID.randomUUID(), Map.of(), true, deltas)));
        var invalid = new java.util.HashMap<>(deltas);
        invalid.put(new BalanceKey(AccountId.island(island.id()), fee.coin()), 81L);
        assertFalse(fee.matches(new TransferResult.Committed(fee.tx(), Map.of(), true, invalid)));
        invalid.remove(new BalanceKey(AccountId.island(island.id()), fee.coin()));
        invalid.put(new BalanceKey(AccountId.island(UUID.randomUUID()), fee.coin()), 80L);
        assertFalse(fee.matches(new TransferResult.Committed(fee.tx(), Map.of(), true, invalid)));
        assertFalse(fee.matches(new TransferResult.Committed(fee.tx(), Map.of(), true, Map.of())));
    }
}

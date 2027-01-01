package com.aether.sky.addon.bank;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService.IslandBalance;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.aether.sky.addon.bank.BankFixtures.handle;
import static com.aether.sky.addon.bank.BankFixtures.proxy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BankSettlementTest {
    @Test
    void bundledRoutingBudgetIsTheDefaultAndExplicitOverridesStandAlone() {
        var shipped = BankConfig.CODEC.decodeOrThrow(YamlLoader.loadResource(getClass(), "/config.yml"));
        var missing = BankConfig.CODEC.decodeOrThrow(YamlSection.EMPTY);
        assertEquals(shipped.daily(), missing.daily());
        assertEquals(Map.of("member", 12L), BankConfig.CODEC.decodeOrThrow(
                YamlLoader.parseString("daily: {member: 12}")).daily());
        assertTrue(BankConfig.CODEC.decodeOrThrow(YamlLoader.parseString("daily: {}")).daily().isEmpty());
        var limited = BankConfig.CODEC.decodeOrThrow(YamlLoader.parseString("daily: {manager: 300, trusted: 0}"));
        assertEquals(0L, BankConfig.resolveDailyLimit(limited.daily(), new SkyService.TemplateRank("trusted", 600)));
        assertThrows(UnsupportedOperationException.class, () -> limited.daily().put("trusted", 1L));
        assertThrows(IllegalArgumentException.class, () -> BankConfig.CODEC.decodeOrThrow(
                YamlLoader.parseString("daily: {trusted: -1}")));
    }

    @Test void interestFailureDoesNotSkipTheNextWaveOrAdvanceTheWrongClock(@TempDir Path dir) {
        var config = BankConfig.CODEC.decodeOrThrow(com.aether.core.config.YamlLoader.parseString("""
                interest: {base-ppm: 20000, interval-hours: 3}
                upkeep: {base: 5}
                """));
        var rows = java.util.stream.IntStream.range(1, 18).mapToObj(i ->
                new IslandBalance(new UUID(0, i), 500)).toList();
        var receipts = new java.util.concurrent.ConcurrentHashMap<UUID, TransferResult.Committed>();
        var sky = settlementSky();
        var ledger = settlementLedger(receipts);
        try (var io = new BackgroundIoExecutor("settle", 3);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("sweep.db"), "sky"), io);
             var books = new BankBooks(handle(db), Object2LongMaps::emptyMap, io)) {
            var bank = new Treasury(io, sky, ledger, id -> CompletableFuture.completedFuture(false), books, () -> config);
            bank.ready = true;
            var task = new BankSettlement(sky, io, bank, config);
            long now = 86_400_000L;
            assertThrows(java.util.concurrent.CompletionException.class, () -> task.run(now, rows).join());
            assertEquals(33, receipts.size());
            assertEquals(1, books.lastSettledDay());
            assertEquals(Long.MIN_VALUE, books.interestHour());
            task.run(now, rows).join();
            assertEquals(34, receipts.size());
            assertEquals(24, books.interestHour());
            task.run(now + 3_600_000L, rows).join();
            assertEquals(34, receipts.size());
        }
    }

    private static SkyService settlementSky() {
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        var modifiers = proxy(IslandModifierService.class, (p, method, args) -> args[2]);
        return proxy(SkyService.class, (p, m, args) -> switch (m.getName()) {
            case "ready" -> true;
            case "currency" -> CurrencyId.COINS;
            case "modifiers" -> modifiers;
            case "lastActiveAt" -> 1L;
            case "island" -> new Island((UUID) args[0], (UUID) args[0], "demo",
                    new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7);
            case "exclusiveSystem" -> {
                if (first.getAndSet(false)) throw new SkyProblem("errors.stale");
                yield ((java.util.function.Supplier<?>) args[1]).get();
            }
            default -> throw new AssertionError(m);
        });
    }

    private static EconomyLedgerService settlementLedger(Map<UUID, TransferResult.Committed> receipts) {
        var registry = new CurrencyRegistry(List.of(new CurrencySpec(CurrencyId.COINS, Component.text("coins"), "$", 0,
                new CurrencySpec.Rules(0, 1000, true, true, 0, true))));
        return proxy(EconomyLedgerService.class, (p, m, args) -> switch (m.getName()) {
            case "currencies" -> registry;
            case "balanceAsync" -> CompletableFuture.completedFuture(500L);
            case "durableReceipt" -> CompletableFuture.completedFuture(receipts.get(args[0]));
            case "executeAtomic" -> {
                var transfer = (LedgerTransfer) args[0];
                var receipt = new TransferResult.Committed(transfer.txId(), Map.of(), false, Map.of());
                assertNull(receipts.putIfAbsent(transfer.txId(), receipt));
                yield receipt;
            }
            case "confirm" -> CompletableFuture.completedFuture(null);
            default -> throw new AssertionError(m);
        });
    }

    @Test void maintenanceAndCappedInterestRespectTheAvailableFunds() {
        var settings = BankConfig.CODEC.decodeOrThrow(com.aether.core.config.YamlLoader.parseString("""
                interest: {enabled: true, base-ppm: 100000, max-interest: 90}
                upkeep: {base: 100, per-size-chunk: 20}
                """));
        assertThrows(IllegalArgumentException.class, () -> BankConfig.CODEC.decodeOrThrow(
                com.aether.core.config.YamlLoader.parseString("capacity: 9223372036854775807\nvip-bonus: 1")));
        assertEquals(90, settings.interest().yieldMinor(1000));
        assertEquals(160, settings.upkeep().charge(1000, 3));
        assertEquals(140, settings.upkeep().charge(140, 3));
        assertEquals(100, new BankConfig.Upkeep(1, Long.MAX_VALUE).charge(100, 31));
        var disabled = BankConfig.CODEC.decodeOrThrow(com.aether.core.config.YamlLoader.parseString("interest: {enabled: false}"));
        assertEquals(0, disabled.interest().yieldMinor(1_000_000));
    }

    @Test void budgetDayIsLocalAndInterestEligibilityUsesTheConfiguredCutoff() {
        long midnight = java.time.Instant.parse("2026-12-27T16:00:00Z").toEpochMilli();
        var config = BankConfig.CODEC.decodeOrThrow(com.aether.core.config.YamlLoader.parseString("""
                treasury: {daily-budget-reset-timezone: Asia/Shanghai, on-island-delete: DESTROY}
                interest: {activity-days: 3, interval-hours: 6}
                """));
        assertEquals(config.policy().day(midnight - 1) + 1, config.policy().day(midnight));
        assertEquals(BankConfig.Delete.DESTROY, config.policy().onDelete());
        assertEquals(6, config.interest().hours());
        assertFalse(config.interest().eligible(0, midnight));
        assertTrue(config.interest().eligible(midnight - 3 * 86_400_000L, midnight));
        assertFalse(config.interest().eligible(midnight - 3 * 86_400_000L - 1, midnight));
        assertThrows(SkyProblem.class, () -> Treasury.Adjustment.parse("deposit"));
    }

    @Test void liquidationWaitsForTheReceiptAndCannotPayTwice(@TempDir Path dir) {
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7);
        var coin = CurrencyId.COINS;
        var configured = new AtomicReference<>(coin);
        var currencies = new CurrencyRegistry(List.of(new CurrencySpec(coin, Component.text("coins"), "$", 0,
                new CurrencySpec.Rules(0, 1000, true, true, 0, true))));
        var funds = new AtomicLong();
        var transfer = new AtomicReference<LedgerTransfer>();
        var confirm = new CompletableFuture<Void>();
        var ledger = proxy(EconomyLedgerService.class, (p, m, args) -> switch (m.getName()) {
            case "currencies" -> currencies;
            case "balanceAsync" -> {
                assertEquals(coin, args[1]);
                yield CompletableFuture.completedFuture(funds.get());
            }
            case "executeAtomic" -> {
                var tx = (LedgerTransfer) args[0];
                assertTrue(transfer.compareAndSet(null, tx));
                assertEquals(AccountId.island(island.id()), tx.legs().getFirst().account());
                assertEquals(0L, funds.addAndGet(tx.legs().getFirst().deltaMinor()));
                yield new TransferResult.Committed(tx.txId(), Map.of(), false, Map.of());
            }
            case "confirm" -> confirm;
            case "durableReceipt" -> {
                var tx = transfer.get();
                if (tx == null) yield CompletableFuture.completedFuture(null);
                assertEquals(tx.txId(), args[0]);
                var legs = new java.util.HashMap<TransferResult.BalanceKey, Long>();
                for (var l : tx.legs()) legs.put(new TransferResult.BalanceKey(l.account(), l.currency()), l.deltaMinor());
                yield CompletableFuture.completedFuture(new TransferResult.Committed(tx.txId(), Map.of(), true, legs));
            }
            case "flush" -> CompletableFuture.completedFuture(0);
            default -> throw new AssertionError(m);
        });
        var sky = proxy(SkyService.class, (p, m, args) -> switch (m.getName()) {
            case "currency" -> configured.get();
            case "island" -> island.id().equals(args[0]) ? island : null;
            case "trusted" -> true;
            default -> throw new AssertionError(m);
        });
        try (var io = new BackgroundIoExecutor("liquidate", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("cash.db"), "sky"), io);
             var books = new BankBooks(handle(db), Object2LongMaps::emptyMap, io)) {
            for (var policy : BankConfig.Delete.values()) {
                configured.set(coin);
                var config = BankConfig.CODEC.decodeOrThrow(com.aether.core.config.YamlLoader.parseString(
                        "treasury: {on-island-delete: " + policy + "}"));
                var bank = new Treasury(io, sky, ledger, ignored -> CompletableFuture.completedFuture(false), books, () -> config);
                assertThrows(SkyProblem.class, () -> bank.liquidation(island));
                bank.ready = true;
                var refund = UUID.randomUUID();
                assertNull(bank.reserveCredit(refund, UUID.randomUUID(), coin));
                try (var fence = bank.reserveCredit(refund, island.id(), coin)) {
                    assertNotNull(fence);
                    assertThrows(SkyProblem.class, () -> bank.liquidation(island));
                }
                funds.set(501);
                if (policy == BankConfig.Delete.REFUND_OWNER) {
                    assertThrows(java.util.concurrent.CompletionException.class, () -> bank.liquidation(island).join());
                }
                funds.set(500);
                var terms = bank.liquidation(island).join();
                assertEquals(policy == BankConfig.Delete.REFUND_OWNER, terms.refundOwner());
                configured.set(CurrencyId.of("tokens"));
                var completion = bank.liquidate(island, terms);
                if (!confirm.isDone()) assertFalse(completion.isDone());
                confirm.complete(null);
                completion.join();
                bank.liquidate(island, terms).join();
                var payout = transfer.getAndSet(null).legs().getLast();
                assertThrows(java.util.concurrent.CompletionException.class, () -> bank.liquidate(island, terms).join());
                assertEquals(terms.refundOwner() ? AccountId.player(island.owner()) : AccountId.SYSTEM_TAX, payout.account());
                assertEquals(coin, payout.currency());
                assertEquals(500, payout.deltaMinor());
            }
        }
    }
}

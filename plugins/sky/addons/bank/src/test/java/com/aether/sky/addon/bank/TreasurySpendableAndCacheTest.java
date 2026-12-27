package com.aether.sky.addon.bank;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerRoutingPolicy.Decision;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyService;
import com.aether.sky.api.SkyService.RoleRank;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TreasurySpendableAndCacheTest {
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
    void startupIsLazyAndBoundedColdCacheProtectsPinnedMembersAndPurgeKeepsDbRows(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("bank-cache", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("cache.db"), "bank"), io)) {
            var db = handle(pool);
            UUID island = UUID.randomUUID();
            List<UUID> players = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            try (var seed = new BankBooks(db, () -> Map.of("default", 1_000L), (i, u) -> new RoleRank("default", 0), io)) {
                for (int i = 0; i < players.size(); i++) {
                    long dep = (i + 1) * 100L;
                    seed.mutate(island, players.get(i), m -> m.recordDeposit(dep));
                }
            }
            try (var books = new BankBooks(db, () -> Map.of("default", 1_000L), (i, u) -> new RoleRank("default", 0), io, 2)) {
                // Lazy startup must not scan sky_bank_members into heap.
                assertEquals(0, books.pinnedCount());
                assertEquals(0L, books.coldCount());

                // Reading 4 distinct rows must keep L2 bounded to 2 while reloading evicted rows accurately.
                for (int i = 0; i < players.size(); i++) {
                    assertEquals((i + 1) * 100L, books.snapshot(island, players.get(i)).contribution());
                }
                assertTrue(books.coldCount() <= 2L);
                assertEquals(100L, books.snapshot(island, players.getFirst()).contribution());

                // Active reservation, dirty row, and pending intent must remain pinned despite L2 pressure and PURGE.
                UUID pRes = players.get(0), pDirty = players.get(1), pIntent = players.get(2), pCold = players.get(3);
                var reservation = java.util.Objects.requireNonNull(books.reserve(island, pRes, 40L, 10L));
                books.mutate(island, pDirty, m -> m.recordDeposit(50L));
                UUID intentTx = UUID.randomUUID();
                assertTrue(books.prepareIntent(intentTx, island, pIntent, CurrencyId.COINS, BankPostings.Kind.DEPOSIT, 75L, null));
                assertEquals(3, books.pinnedCount());

                assertEquals(400L, books.snapshot(island, pCold).contribution());
                books.evictIslandCold(island);
                assertEquals(0L, books.coldCount());
                assertEquals(3, books.pinnedCount());
                assertEquals(250L, books.snapshot(island, pDirty).contribution());

                books.release(island, pRes, reservation);
                assertEquals(2, books.pinnedCount());
                var receipt = new TransferResult.Committed(intentTx, Map.of(), false, Map.of(
                        new TransferResult.BalanceKey(AccountId.island(island), CurrencyId.COINS), 75L,
                        new TransferResult.BalanceKey(AccountId.player(pIntent), CurrencyId.COINS), -75L));
                books.completeAndFlush(intentTx, receipt).join();
                assertEquals(0, books.pinnedCount());

                books.evictIslandCold(island);
                assertEquals(0L, books.coldCount());
            }
            // PURGE cold eviction never deletes database rows.
            try (var reopened = new BankBooks(db, () -> Map.of("default", 1_000L), (i, u) -> new RoleRank("default", 0), io)) {
                assertEquals(250L, reopened.snapshot(island, players.get(1)).contribution());
                assertEquals(375L, reopened.snapshot(island, players.get(2)).contribution());
                assertEquals(400L, reopened.snapshot(island, players.get(3)).contribution());
            }
        }
    }

    @Test
    void islandBulkLoadPreservesPinnedDirtyStateAndConcurrentMutationsNeverSplitBrain(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("bank-bulk", 4);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("bulk.db"), "bank"), io)) {
            var db = handle(pool);
            UUID island = UUID.randomUUID();
            UUID m1 = UUID.randomUUID(), m2 = UUID.randomUUID(), m3 = UUID.randomUUID();
            try (var seed = new BankBooks(db, () -> Map.of("default", 10_000L), (i, u) -> new RoleRank("default", 0), io)) {
                seed.mutate(island, m1, m -> m.recordDeposit(100L));
                seed.mutate(island, m2, m -> m.recordDeposit(200L));
            }
            try (var books = new BankBooks(db, () -> Map.of("default", 10_000L), (i, u) -> new RoleRank("default", 0), io, 2)) {
                // Dirty m1 in memory (150) while DB still holds 100; m2 is cold in DB (200); m3 absent (0).
                books.mutate(island, m1, m -> m.recordDeposit(50L));
                var totals = books.loadContributionsAsync(island, Set.of(m1, m2, m3)).join();
                assertEquals(150L, totals.getLong(m1));
                assertEquals(200L, totals.getLong(m2));
                assertEquals(0L, totals.getLong(m3));

                // Hammer concurrent reserve/commit, flush, cold reads, and eviction on tiny L2 cache.
                long day = 50L;
                List<CompletableFuture<Void>> workers = new ArrayList<>();
                for (int w = 0; w < 4; w++) {
                    workers.add(io.run(() -> {
                        for (int i = 0; i < 40; i++) {
                            var res = java.util.Objects.requireNonNull(books.reserve(island, m1, 2L, day));
                            books.mutate(island, m1, m -> m.commitWithdrawal(res, 2L, 0L));
                            if ((i & 7) == 0) books.evictIslandCold(island);
                        }
                    }));
                }
                workers.add(io.run(() -> {
                    for (int i = 0; i < 25; i++) {
                        books.mutate(island, m3, m -> m.recordDeposit(1L));
                        books.flush().join();
                        books.evictIslandCold(island);
                    }
                }));
                workers.add(io.run(() -> {
                    for (int i = 0; i < 40; i++) {
                        books.loadContributionsAsync(island, Set.of(m1, m2, m3)).join();
                    }
                }));
                CompletableFuture.allOf(workers.toArray(CompletableFuture[]::new)).join();
                books.flush().join();
                assertEquals(320L, books.snapshot(island, m1).spent());
                assertEquals(25L, books.snapshot(island, m3).contribution());
            }
            try (var reopened = new BankBooks(db, () -> Map.of("default", 10_000L), (i, u) -> new RoleRank("default", 0), io)) {
                assertEquals(320L, reopened.snapshot(island, m1).spent());
                assertEquals(150L, reopened.snapshot(island, m1).contribution());
                assertEquals(25L, reopened.snapshot(island, m3).contribution());
            }
        }
    }

    @Test
    void spendableAsyncReflectsReadinessPermissionsDailyQuotaReservationsAndBalance(@TempDir Path dir) {
        var coin = CurrencyId.COINS;
        var currencies = new CurrencyRegistry(List.of(new CurrencySpec(coin, Component.text("coins"), "$", 0,
                new CurrencySpec.Rules(0, Long.MAX_VALUE, true, true, 0, true))));
        var balance = new AtomicLong(500L);
        var ledger = proxy(EconomyLedgerService.class, (p, method, args) -> switch (method.getName()) {
            case "currencies" -> currencies;
            case "balanceMinor" -> balance.get();
            case "balanceAsync" -> CompletableFuture.completedFuture(balance.get());
            default -> throw new AssertionError(method);
        });
        UUID owner = UUID.randomUUID(), actor = UUID.randomUUID(), outsider = UUID.randomUUID();
        var island = new Island(UUID.randomUUID(), owner, "demo",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        var allowed = new AtomicBoolean(true);
        var actorRank = new AtomicReference<>(new RoleRank("treasurer", 600));
        var modifiers = proxy(IslandModifierService.class, (p, method, args) -> args[2]);
        var sky = proxy(SkyService.class, (p, method, args) -> switch (method.getName()) {
            case "currency" -> coin;
            case "island" -> island;
            case "member" -> args[0].equals(outsider) ? null : island;
            case "allowed" -> allowed.get();
            case "allowedAsync" -> CompletableFuture.completedFuture(allowed.get());
            case "roleRank" -> args[1].equals(owner) ? new RoleRank("owner", 1000) : actorRank.get();
            case "roleRankAsync" -> CompletableFuture.completedFuture(
                    args[1].equals(owner) ? new RoleRank("owner", 1000) : actorRank.get());
            case "modifiers" -> modifiers;
            default -> throw new AssertionError(method);
        });
        var budgets = Map.of("owner", Long.MAX_VALUE, "manager", 200L, "member", 50L, "default", 0L);
        var config = new BankConfig(10_000L, 0L, 0L, budgets, 0, 0, new BankConfig.Interest(0, 0, 0), 0L);
        try (var io = new BackgroundIoExecutor("spendable", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("spend.db"), "bank"), io);
             var books = new BankBooks(handle(pool), () -> budgets, sky::roleRank, io)) {
            var bank = new Treasury(io, sky, ledger, u -> CompletableFuture.completedFuture(false), books, () -> config);

            // Not ready -> 0
            assertEquals(0L, bank.spendableAsync(island.id(), actor).join());
            bank.ready = true;
            // Non-member -> 0
            assertEquals(0L, bank.spendableAsync(island.id(), outsider).join());
            // Missing permission -> 0
            allowed.set(false);
            assertEquals(0L, bank.spendableAsync(island.id(), actor).join());
            allowed.set(true);

            // Custom role treasurer (priority 600) inherits manager budget (200) < balance (500).
            assertEquals(200L, bank.spendableAsync(island.id(), actor).join());
            // Lower balance caps spendable amount.
            balance.set(120L);
            assertEquals(120L, bank.spendableAsync(island.id(), actor).join());
            balance.set(500L);

            // In-flight routed expense reservation immediately reduces spendable allowance.
            UUID tx = UUID.randomUUID();
            var req = new LedgerRoutingPolicy.RoutingRequest(
                    new LedgerRoutingPolicy.Context(tx, TxChannel.ISLAND_BANK, "test", "upgrade"),
                    actor, actor, island.id(), coin, 80L);
            assertInstanceOf(Decision.Allow.class, bank.planExpense(req, ledger));
            assertEquals(120L, bank.spendableAsync(island.id(), actor).join());

            // Over-budget expense falls back directly to player wallet instead of reserving.
            var overReq = new LedgerRoutingPolicy.RoutingRequest(
                    new LedgerRoutingPolicy.Context(UUID.randomUUID(), TxChannel.ISLAND_BANK, "test", "upgrade"),
                    actor, actor, island.id(), coin, 121L);
            assertEquals(Decision.Direct.INSTANCE, bank.planExpense(overReq, ledger));

            // Owner with Long.MAX_VALUE daily budget never overflows even with spent/reserved > 0.
            long today = MoneyMath128.utcEpochDay(System.currentTimeMillis());
            var ownerRes = java.util.Objects.requireNonNull(books.reserve(island.id(), owner, 100L, today));
            books.mutate(island.id(), owner, m -> m.commitWithdrawal(ownerRes, 100L, 0L));
            assertNotNull(books.reserve(island.id(), owner, 50L, today));
            assertEquals(500L, bank.spendableAsync(island.id(), owner).join());
        }
    }
}

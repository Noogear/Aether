package com.aether.sky.addon.warps;

import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.addon.warps.WarpCommands.Mode;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.TransferResult;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WarpStoreTest {
    static SharedDatabaseRegistry.Handle handle(DatabasePool pool) {
        return new SharedDatabaseRegistry.Handle() {
            @Override public DatabasePool pool() { return pool; }
            @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
            @Override public String table(String logicalName) { return logicalName; }
        };
    }

    @Test
    void deliveredFeesSurviveRejectionAndNotificationFailure(@TempDir Path dir) {
        var log = org.slf4j.LoggerFactory.getLogger(WarpStoreTest.class);
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "home",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        var payment = new WarpPayouts.Payment(UUID.randomUUID(), island.id(), island.owner(), UUID.randomUUID(),
                CurrencyId.COINS, 100L, 100_000, true);
        var fee = IslandBankService.VisitorFee.of(payment.tx(), payment.actor(), payment.coin(), payment.fee(), payment.tax());
        var wallet = fee.payout(List.of(new com.aether.gameplay.economy.LedgerTransfer.Leg(
                com.aether.gameplay.economy.AccountId.player(payment.owner()), payment.coin(), fee.net(), true, 1_000L)));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> fee.payout(List.of()));
        assertEquals(90L, wallet.legs().getLast().deltaMinor());
        assertEquals(0L, wallet.legs().stream().mapToLong(l -> l.deltaMinor()).sum());
        assertEquals(payment.tx(), wallet.txId());
        var notices = new AtomicInteger();
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "ready" -> true;
                    case "island" -> island;
                    case "exclusiveSystem" -> ((java.util.function.Supplier<?>) args[1]).get();
                    case "formatMoney" -> "90";
                    case "notifyPlayer" -> {
                        notices.incrementAndGet();
                        throw new IllegalStateException("offline");
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        try (var io = new BackgroundIoExecutor("warp-retry", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("payment.db"), "warps"), io);
             var root = ComponentContainer.root("test", ex -> { throw new AssertionError(ex); })) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            var db = handle(pool);
            var sink = new WarpStore.VisitSink() {
                @Override public void enqueue(UUID id) {}
                @Override public void close() {}
            };
            try (var store = new WarpStore(sky, db, ignored -> {}, ignored -> sink)) {
                var calls = new AtomicInteger();
                root.register(IslandBankService.class, bank(payment, calls));
                var receipts = new AtomicInteger();
                root.register(EconomyLedgerService.class, receipts(payment, receipts));
                var host = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                        new Class<?>[]{Plugin.class}, (p, m, a) -> null);
                AetherServiceHub.install(host, root);
                try {
                    var payouts = new WarpPayouts(sky, db, log);
                    var charge = UUID.randomUUID();
                    payouts.prepare(payment, charge).join();
                    assertEquals(charge.toString(), pool.read(s -> s.queryOne("SELECT charge_id FROM sky_warp_payouts",
                            SqlSession.ParamBinder.NONE, r -> r.getString(1))));
                    payouts.retry().join();
                    assertEquals(0, calls.get());
                    org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                            () -> pool.writeTransactionVoid(s -> {
                                payouts.arrived(s, payment);
                                throw new IllegalStateException("acknowledgement failed");
                            }));
                    payouts.retry().join();
                    assertEquals(0, calls.get());
                    pool.writeTransactionVoid(s -> payouts.arrived(s, payment));
                    payouts.cancel(payment).join();
                    payouts.send(payment).join();
                    assertEquals(1, calls.get());
                    var restarted = new WarpPayouts(sky, db, log);
                    restarted.retry().join();
                    restarted.retry().join();
                    assertEquals(2, calls.get());
                    assertEquals(1, notices.get());
                    checkDurableReplay(pool, payment, restarted);
                    assertEquals(66, receipts.get());
                    assertEquals(2, calls.get());
                    assertEquals(1, notices.get());
                } finally {
                    AetherServiceHub.uninstall(host);
                }
            }
        }
    }

    private static TransferResult.Committed paid(WarpPayouts.Payment p, UUID tx, boolean replay) {
        return new TransferResult.Committed(tx, Map.of(), replay, Map.of(
                new BalanceKey(AccountId.SYSTEM_SINK, p.coin()), -100L,
                new BalanceKey(AccountId.SYSTEM_TAX, p.coin()), 10L,
                new BalanceKey(AccountId.island(p.island()), p.coin()), 90L));
    }

    private static EconomyLedgerService receipts(WarpPayouts.Payment pending, AtomicInteger found) {
        return (EconomyLedgerService) Proxy.newProxyInstance(EconomyLedgerService.class.getClassLoader(),
                new Class<?>[]{EconomyLedgerService.class}, (p, m, args) -> {
                    if (!m.getName().equals("durableReceipt")) throw new UnsupportedOperationException(m.getName());
                    UUID tx = (UUID) args[0];
                    if (tx.equals(pending.tx())) return CompletableFuture.completedFuture(null);
                    found.incrementAndGet();
                    return CompletableFuture.completedFuture(paid(pending, tx, true));
                });
    }

    private static void checkDurableReplay(DatabasePool pool, WarpPayouts.Payment template, WarpPayouts restarted) {
        // More than a full recovery page. A crash after ledger commit must not select another destination.
        for (int i = 0; i < 66; i++) {
            var payment = new WarpPayouts.Payment(UUID.randomUUID(), template.island(), template.owner(),
                    template.actor(), template.coin(), template.fee(), template.tax(), true);
            restarted.prepare(payment, UUID.randomUUID()).join();
            pool.writeTransactionVoid(s -> restarted.arrived(s, payment));
        }
        restarted.retry().join();
        int remaining = pool.read(s -> s.queryOne("SELECT COUNT(*) FROM sky_warp_payouts",
                SqlSession.ParamBinder.NONE, row -> row.getInt(1)));
        assertEquals(0, remaining);
    }

    private static IslandBankService bank(WarpPayouts.Payment payment, AtomicInteger calls) {
        return (IslandBankService) Proxy.newProxyInstance(IslandBankService.class.getClassLoader(),
                new Class<?>[]{IslandBankService.class}, (p, m, args) -> switch (m.getName()) {
                    case "currency" -> payment.coin();
                    case "creditPrepaid" -> {
                        assertEquals(payment.tx(), ((IslandBankService.VisitorFee) args[1]).tx());
                        TransferResult result = calls.incrementAndGet() == 1
                                ? new TransferResult.Rejected(payment.tx(), EconomyError.BALANCE_CAP_EXCEEDED, "full")
                                : paid(payment, payment.tx(), false);
                        yield CompletableFuture.completedFuture(result);
                    }
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    @Test
    void labelIndexReverseFavoritesDirtySortAndBatchedVisitsWork(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("warp-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("warps.db"), "warps"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            UUID islandId = UUID.randomUUID();
            pool.writeTransactionVoid(s -> s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, islandId.toString())));
            var handle = handle(pool);
            var locked = new java.util.concurrent.atomic.AtomicBoolean();
            SkyService sky = (SkyService) Proxy.newProxyInstance(
                    SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "cap" -> 5;
                        case "island" -> new Island((UUID) args[0], (UUID) args[0], "home",
                                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
                        case "locked" -> locked.get();
                        case "refreshMapPois" -> null;
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            WarpStore.VisitSink noOpSink = new WarpStore.VisitSink() {
                @Override public void enqueue(UUID id) {}
                @Override public void close() {}
            };
            try (WarpStore store = new WarpStore(sky, handle, ignored -> {}, ignored -> noOpSink)) {
                Island island = new Island(islandId, UUID.randomUUID(), "home",
                        new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
                IslandSpot spot = new IslandSpot("world", 0, 64, 0, 0, 0);
                Warp a = new Warp(UUID.randomUUID(), islandId, spot, new Warp.Listing("Alpha", "shop", 200),
                        Warp.Access.PUBLIC, 0, 1, 0, 100L);
                Warp b = new Warp(UUID.randomUUID(), islandId, spot, new Warp.Listing("Beta", "", 50),
                        Warp.Access.PUBLIC, 0, 1, 0, 200L);
                store.save(island, a).join();
                store.save(island, b).join();
                String category = pool.read(s -> s.queryOne("SELECT category FROM sky_warps WHERE id=?",
                        p -> p.setString(1, b.id().toString()), r -> r.getString(1)));
                assertEquals("", category);
                store.rebuildSorted();
                assertEquals(1, store.byLabel("ALPHA").size());
                assertEquals(b.id(), store.order(Mode.LIST, islandId).get(0));
                assertEquals(b.id(), store.order(Mode.PRICE, islandId).get(0));

                UUID fan = UUID.randomUUID();
                store.star(fan, a.id()).join();
                assertTrue(store.favorite(fan, a.id()));

                store.recordVisit(a.id());
                store.recordVisit(a.id());
                store.flushVisits(List.of(a.id(), a.id()));
                store.rebuildSorted();
                assertEquals(a.id(), store.order(Mode.POPULAR, islandId).get(0));
                assertEquals(a.id(), store.order(Mode.NAME, islandId).get(0));
                var keys = WarpRanking.placeholders(sky, store, i -> "offline-owner");
                assertEquals(2, store.ranking.publicCounts().getInt(islandId));
                assertEquals(0, store.ranking.publicCounts().getInt(UUID.randomUUID()));
                assertEquals("2", keys.resolve(null, "public_count"));
                assertEquals("Alpha", keys.resolve(null, "top_favorites_1_name"));
                assertEquals("offline-owner", keys.resolve(null, "top_popular_1_owner"));
                assertEquals("7", keys.resolve(null, "top_popular_1_value"));
                assertEquals("2", keys.resolve(null, "top_visits_1_value"));
                assertNull(keys.resolve(null, "top_visits_-1_value"));
                assertNull(keys.resolve(null, "top_visits_9999999999_value"));
                assertEquals("", keys.resolve(null, "top_visits_3_value"));
                store.refresh(new WarpConfig.Directory(true, 0, true, true, 2, 11, 100, Map.of(), Set.of()), ignored -> true);
                store.rebuildSorted();
                assertEquals("15", keys.resolve(null, "top_popular_1_value"));
                var snapshot = store.ranking;
                store.refresh(new WarpConfig.Directory(true, 0, true, true, 2, 11, 100, Map.of(), Set.of()), ignored -> true);
                store.rebuildSorted();
                org.junit.jupiter.api.Assertions.assertSame(snapshot, store.ranking);
                locked.set(true);
                assertEquals("", keys.resolve(null, "top_visits_1_name"));
                assertEquals("", keys.resolve(null, "top_favorites_1_owner"));
                store.recordVisit(b.id());
                store.rebuildSorted();
                assertTrue(store.ranking.publicFavorites().isEmpty());
                locked.set(false);
                store.recordVisit(b.id());
                store.rebuildSorted();
                var favorites = store.ranking.favorites();
                store.recordVisit(b.id());
                store.rebuildSorted();
                org.junit.jupiter.api.Assertions.assertSame(favorites, store.ranking.favorites());
                assertEquals(a.id(), store.ranking.publicFavorites().getFirst().id());
                long persisted = pool.read(s -> s.queryOne("SELECT visits FROM sky_warps WHERE id=?",
                        p -> p.setString(1, a.id().toString()), r -> r.getLong(1)));
                assertEquals(2L, persisted);

                assertEquals(2L, store.require(store.order(Mode.PRICE, islandId).get(1)).visits());
                checkMetadata(pool, store, island, a, fan);
                store.forget(a.id());
                assertFalse(store.entries.containsKey(a.id()));
                assertTrue(store.byLabel("alpha").isEmpty());
                assertFalse(store.favorite(fan, a.id()));
            }
        }
    }

    private static void checkMetadata(DatabasePool pool, WarpStore store, Island island, Warp warp, UUID fan) {
        var duplicate = new Warp(UUID.randomUUID(), island.id(), warp.spot(), new Warp.Listing("ALPHA", "", 0),
                Warp.Access.PUBLIC, 0, 1, 0);
        assertThrows(SkyProblem.class, () -> store.save(island, duplicate));
        assertEquals(List.of("Alpha"), store.suggest("AlP", w -> true));
        assertEquals(List.of(), store.suggest("al", w -> false));
        var listing = new Warp.Listing("Market", "shop", 22, "<gold>Tools</gold>", "head:alex");
        var gate = new Warp.Access("hash", Set.of(fan), 555, false, false, true);
        var edit = warp.edit(listing, gate);
        var failed = store.save(island, edit, work -> pool.writeVoidAsync(s -> {
            work.execute(s);
            throw new IllegalStateException("Rollback fee payment");
        }));
        assertThrows(java.util.concurrent.CompletionException.class, failed::join);
        assertEquals("Alpha", store.require(warp.id()).listing().label());
        store.save(island, edit).join();
        assertThrows(SkyProblem.class, () -> store.save(island, edit));
        assertEquals(List.of(), store.suggest("alpha", w -> true));
        assertTrue(store.byLabel("alpha").isEmpty());
        assertEquals(2, store.require(warp.id()).visits());
        pool.read(s -> {
            store.load(s);
            store.loadFavorites(s);
            return null;
        });
        store.rebuildSorted();
        var actual = store.require(warp.id());
        assertEquals(listing, actual.listing());
        assertEquals(gate, actual.access());
        assertEquals(2, actual.visits());
        assertEquals(1, store.favorites(warp.id()));
        assertEquals(List.of("Market"), store.suggest("ma", w -> true));
        assertEquals(warp.id(), store.order(Mode.FAVORITES, fan).get(0));
        assertEquals(1, store.ranking.publicCounts().getInt(island.id()));
    }

    @Test
    void resetClearsOnlyTargetIslandWarpsFavoritesAndReloadIsIdempotent(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("warp-reset", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("reset.db"), "warps"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            UUID islandA = UUID.randomUUID(), islandB = UUID.randomUUID();
            pool.writeTransactionVoid(s -> {
                s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, islandA.toString()));
                s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, islandB.toString()));
            });
            var refreshes = new AtomicInteger();
            SkyService sky = (SkyService) Proxy.newProxyInstance(
                    SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "cap" -> 5;
                        case "island" -> new Island((UUID) args[0], (UUID) args[0], "home",
                                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
                        case "locked" -> false;
                        case "refreshMapPois" -> {
                            refreshes.incrementAndGet();
                            yield null;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            WarpStore.VisitSink noOpSink = new WarpStore.VisitSink() {
                @Override public void enqueue(UUID id) {}
                @Override public void close() {}
            };
            try (WarpStore store = new WarpStore(sky, handle(pool), Runnable::run, ignored -> noOpSink)) {
                var aIsland = new Island(islandA, UUID.randomUUID(), "A",
                        new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
                var bIsland = new Island(islandB, UUID.randomUUID(), "B",
                        new Island.Area(1, 0, 32, 3, 31, 80), "classic", 1);
                var spot = new IslandSpot("world", 0, 64, 0, 0, 0);
                Warp wa = new Warp(UUID.randomUUID(), islandA, spot, new Warp.Listing("ShopA", "shop", 10),
                        Warp.Access.PUBLIC, 999_999L, 1, 0, 100L);
                Warp wb = new Warp(UUID.randomUUID(), islandB, spot, new Warp.Listing("ShopB", "shop", 20),
                        Warp.Access.PUBLIC, System.currentTimeMillis() + 120_000L, 1, 0, 200L);
                store.save(aIsland, wa).join();
                store.save(bIsland, wb).join();
                store.onChanged(new SkyEvents.Changed(null, bIsland, SkyEvents.Changed.Kind.DELETE, null));
                assertTrue(store.sponsors.advertised(System.currentTimeMillis()).isEmpty());
                store.onChanged(new SkyEvents.Changed(null, bIsland, SkyEvents.Changed.Kind.RESTORE, null));
                assertEquals(List.of(wb.id()), store.sponsors.advertised(System.currentTimeMillis()));
                var pending = wb.access(wb.access().password("test"));
                var renewed = wb.promote(wb.promoted() + 60_000L);
                store.save(bIsland, renewed).join();
                assertThrows(SkyProblem.class, () -> store.save(bIsland, pending, work -> {
                    throw new AssertionError("Stale confirmation must fail before purchase");
                }));
                assertEquals(renewed.promoted(), store.require(wb.id()).promoted());
                assertEquals(List.of(wb.id()), store.sponsors.advertised(System.currentTimeMillis()));
                store.save(bIsland, renewed.access(pending.access())).join();
                assertTrue(store.sponsors.advertised(System.currentTimeMillis()).isEmpty());
                long promoted = pool.read(s -> s.queryOne("SELECT promoted_until FROM sky_warps WHERE id=?",
                        p -> p.setString(1, wb.id().toString()), r -> r.getLong(1)));
                assertEquals(0L, promoted);
                UUID fan = UUID.randomUUID();
                store.star(fan, wa.id()).join();
                store.star(fan, wb.id()).join();

                int beforeRefresh = refreshes.get();
                SkyService.ResetChange change = store.reset(aIsland);
                assertFalse(change.resetSize());
                pool.writeTransactionVoid(change.write());
                change.publish().run();

                assertTrue(store.ofIsland(islandA).isEmpty());
                assertTrue(store.byLabel("shopa").isEmpty());
                assertFalse(store.favorite(fan, wa.id()));
                assertEquals(1, store.ofIsland(islandB).size());
                assertTrue(store.favorite(fan, wb.id()));
                assertTrue(refreshes.get() > beforeRefresh);

                // Database cascades favorites and reload clears stale memory cleanly.
                Integer remainingA = pool.read(s -> s.queryOne("SELECT COUNT(*) FROM sky_warps WHERE island_id=?",
                        p -> p.setString(1, islandA.toString()), r -> r.getInt(1)));
                Integer remainingFavs = pool.read(s -> s.queryOne("SELECT COUNT(*) FROM sky_warp_favorites",
                        SqlSession.ParamBinder.NONE, r -> r.getInt(1)));
                assertEquals(0, remainingA);
                assertEquals(1, remainingFavs);

                pool.read(s -> {
                    store.load(s);
                    store.loadFavorites(s);
                    return null;
                });
                assertEquals(1, store.entries.size());
                assertEquals(Set.of(wb.id()), store.favoritesOf(fan));

                var active = new java.util.concurrent.atomic.AtomicReference<>(bIsland);
                var locked = new java.util.concurrent.atomic.AtomicBoolean(false);
                SkyService pubSky = (SkyService) Proxy.newProxyInstance(
                        SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                        (p, m, a) -> switch (m.getName()) {
                            case "island" -> active.get();
                            case "locked" -> locked.get();
                            default -> throw new UnsupportedOperationException(m.getName());
                        });
                assertTrue(wb.publiclyOpen(pubSky, 1000L, WarpConfig.Directory.DEFAULT));
                locked.set(true);
                assertFalse(wb.publiclyOpen(pubSky, 1000L, WarpConfig.Directory.DEFAULT));
                locked.set(false);
                active.set(null);
                assertFalse(wb.publiclyOpen(pubSky, 1000L, WarpConfig.Directory.DEFAULT));
                active.set(bIsland);
                var pwWarp = new Warp(wb.id(), wb.island(), spot, wb.listing(),
                        Warp.Access.PUBLIC.password("hash"), 0, 1, 0, 100L);
                assertFalse(pwWarp.publiclyOpen(pubSky, 1000L, WarpConfig.Directory.DEFAULT));
                var tempLocked = new Warp(wb.id(), wb.island(), spot, wb.listing(),
                        Warp.Access.PUBLIC.lock(false, 2000L), 0, 1, 0, 100L);
                assertFalse(tempLocked.publiclyOpen(pubSky, 1000L, WarpConfig.Directory.DEFAULT));
                assertTrue(tempLocked.publiclyOpen(pubSky, 2000L, WarpConfig.Directory.DEFAULT));
            }
        }
    }
}

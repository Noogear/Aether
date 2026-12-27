package com.aether.sky.addon.warps;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WarpStoreTest {
    private static SharedDatabaseRegistry.Handle handle(DatabasePool pool) {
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
                CurrencyId.COINS, 100L, 100_000);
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
                    payouts.send(payment).join();
                    assertEquals(1, calls.get());
                    var restarted = new WarpPayouts(sky, db, log);
                    restarted.retry().join();
                    restarted.retry().join();
                    assertEquals(2, calls.get());
                    assertEquals(1, notices.get());
                } finally {
                    AetherServiceHub.uninstall(host);
                }
            }
        }
    }

    private static IslandBankService bank(WarpPayouts.Payment payment, AtomicInteger calls) {
        return (IslandBankService) Proxy.newProxyInstance(IslandBankService.class.getClassLoader(),
                new Class<?>[]{IslandBankService.class}, (p, m, args) -> switch (m.getName()) {
                    case "currency" -> payment.coin();
                    case "creditPrepaid" -> {
                        assertEquals(payment.tx(), ((IslandBankService.VisitorFee) args[1]).tx());
                        TransferResult result = calls.incrementAndGet() == 1
                                ? new TransferResult.Rejected(payment.tx(), EconomyError.BALANCE_CAP_EXCEEDED, "full")
                                : new TransferResult.Committed(payment.tx(), Map.of(), false, Map.of());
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
            SkyService sky = (SkyService) Proxy.newProxyInstance(
                    SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "cap" -> 5;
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
                        new Warp.Access("", Set.of(), 0), 0, 1, 0, 100L);
                Warp b = new Warp(UUID.randomUUID(), islandId, spot, new Warp.Listing("Beta", "", 50),
                        new Warp.Access("", Set.of(), 0), 0, 1, 0, 200L);
                store.save(island, a).join();
                store.save(island, b).join();
                String category = pool.read(s -> s.queryOne("SELECT category FROM sky_warps WHERE id=?",
                        p -> p.setString(1, b.id().toString()), r -> r.getString(1)));
                assertEquals("", category);
                store.rebuildSorted();
                assertEquals(1, store.byLabel("ALPHA").size());
                assertEquals(b.id(), store.sorted("RECENT").findFirst().orElseThrow().id());
                assertEquals(b.id(), store.sorted("PRICE").findFirst().orElseThrow().id());

                UUID fan = UUID.randomUUID();
                store.star(fan, a.id()).join();
                assertTrue(store.favorite(fan, a.id()));

                store.recordVisit(a.id());
                store.recordVisit(a.id());
                store.flushVisits(List.of(a.id(), a.id()));
                store.rebuildSorted();
                assertEquals(a.id(), store.sorted("POPULAR").findFirst().orElseThrow().id());
                long persisted = pool.read(s -> s.queryOne("SELECT visits FROM sky_warps WHERE id=?",
                        p -> p.setString(1, a.id().toString()), r -> r.getLong(1)));
                assertEquals(2L, persisted);

                assertEquals(2L, store.sorted("PRICE").filter(w -> w.id().equals(a.id())).findFirst().orElseThrow().visits());
                store.forget(a.id());
                assertTrue(store.sorted("POPULAR").noneMatch(w -> w.id().equals(a.id())));
                assertTrue(store.byLabel("alpha").isEmpty());
                assertFalse(store.favorite(fan, a.id()));
            }
        }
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
                        new Warp.Access("", Set.of(), 0), 999_999L, 1, 0, 100L);
                Warp wb = new Warp(UUID.randomUUID(), islandB, spot, new Warp.Listing("ShopB", "shop", 20),
                        new Warp.Access("", Set.of(), 0), 999_999L, 1, 0, 200L);
                store.save(aIsland, wa).join();
                store.save(bIsland, wb).join();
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
                assertTrue(wb.isPubliclyOpen(pubSky, 1000L));
                locked.set(true);
                assertFalse(wb.isPubliclyOpen(pubSky, 1000L));
                locked.set(false);
                active.set(null);
                assertFalse(wb.isPubliclyOpen(pubSky, 1000L));
                active.set(bIsland);
                var pwWarp = new Warp(wb.id(), wb.island(), spot, wb.listing(),
                        new Warp.Access("hash", Set.of(), 0), 0, 1, 0, 100L);
                assertFalse(pwWarp.isPubliclyOpen(pubSky, 1000L));
                var tempLocked = new Warp(wb.id(), wb.island(), spot, wb.listing(),
                        new Warp.Access("", Set.of(), 2000L), 0, 1, 0, 100L);
                assertFalse(tempLocked.isPubliclyOpen(pubSky, 1000L));
                assertTrue(tempLocked.isPubliclyOpen(pubSky, 2000L));
            }
        }
    }
}

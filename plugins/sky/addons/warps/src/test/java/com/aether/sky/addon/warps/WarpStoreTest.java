package com.aether.sky.addon.warps;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WarpStoreTest {
    @Test
    void labelIndexReverseFavoritesDirtySortAndBatchedVisitsWork(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("warp-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("warps.db"), "warps"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            UUID islandId = UUID.randomUUID();
            pool.writeTransactionVoid(s -> s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, islandId.toString())));
            var handle = new SharedDatabaseRegistry.Handle() {
                @Override public DatabasePool pool() { return pool; }
                @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
                @Override public String table(String logicalName) { return logicalName; }
            };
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
                        new Island.Area(0, 0, 32, 3, 31, 80), "classic", false, 1);
                IslandSpot spot = new IslandSpot("world", 0, 64, 0, 0, 0);
                Warp a = new Warp(UUID.randomUUID(), islandId, spot, new Warp.Listing("Alpha", "shop", 200),
                        new Warp.Access("", Set.of(), 0), 0, 1, 0, 100L);
                Warp b = new Warp(UUID.randomUUID(), islandId, spot, new Warp.Listing("Beta", "farm", 50),
                        new Warp.Access("", Set.of(), 0), 0, 1, 0, 200L);
                store.save(island, a).join();
                store.save(island, b).join();
                store.rebuildSorted();
                assertEquals(1, store.byLabel("ALPHA").size());
                assertEquals(b.id(), store.sortedSnapshot("RECENT").getFirst().id());
                assertEquals(b.id(), store.sortedSnapshot("PRICE").getFirst().id());

                UUID fan = UUID.randomUUID();
                store.star(fan, a.id()).join();
                assertTrue(store.favorite(fan, a.id()));

                store.recordVisit(a.id());
                store.recordVisit(a.id());
                store.flushVisits(List.of(a.id(), a.id()));
                store.rebuildSorted();
                assertEquals(a.id(), store.sortedSnapshot("POPULAR").getFirst().id());
                long persisted = pool.read(s -> s.queryOne("SELECT visits FROM sky_warps WHERE id=?",
                        p -> p.setString(1, a.id().toString()), r -> r.getLong(1)));
                assertEquals(2L, persisted);

                store.forget(a.id());
                assertTrue(store.byLabel("alpha").isEmpty());
                assertFalse(store.favorite(fan, a.id()));
            }
        }
    }
}

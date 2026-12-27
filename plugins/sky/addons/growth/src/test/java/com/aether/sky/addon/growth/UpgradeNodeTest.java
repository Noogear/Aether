package com.aether.sky.addon.growth;

import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class UpgradeNodeTest {
    @Test
    void formulasDependenciesAndConfigDefaults() {
        var cfg = UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/upgrades.yml")));
        assertTrue(cfg.resetKeepsUpgrades());
        assertTrue(cfg.epoch() > 0L);
        assertEquals(10_000_000L, cfg.bankCapacityNode().step());
        var tree = cfg.nodes();
        assertEquals(40_000L, tree.require("size").price(2));
        assertEquals(tree.require("size").prices()[2], tree.require("size").price(2));
        assertEquals(100_000_000L, tree.require("bank_capacity_minor").step() * 10);
        assertThrows(IllegalStateException.class, () -> tree.require("island_fly").price(2));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {requires: [b]}\nb: {requires: [a]}")));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {cost: '-1'}")));
    }

    @Test
    void growthLoadIsIdempotentAndResetPurgeClearTiers(@TempDir Path dir) {
        var raw = """
                reset-keeps-upgrades: false
                nodes:
                  size: { base: 3, step: 2, limit: 5, points: 5, cost: '100 * level' }
                  members: { base: 4, step: 1, limit: 5, points: 2, cost: '50 * level' }
                """;
        var cfgRef = new AtomicReference<>(UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.parseString(raw)));
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (p, m, a) -> switch (m.getName()) {
                    case "islands" -> List.of();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        try (var io = new BackgroundIoExecutor("growth-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("growth.db"), "growth"), io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)"));
            UUID islandId = UUID.randomUUID();
            pool.writeTransactionVoid(s -> s.update("INSERT INTO sky_islands(id) VALUES(?)",
                    p -> p.setString(1, islandId.toString())));
            var handle = new SharedDatabaseRegistry.Handle() {
                @Override public DatabasePool pool() { return pool; }
                @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
                @Override public String table(String logicalName) { return logicalName; }
            };
            var growth = new Growth(sky, handle, cfgRef::get, Runnable::run);
            pool.writeTransactionVoid(s -> s.update(
                    "INSERT INTO sky_island_upgrades(island_id,node_id,tier) VALUES(?,'size',2)",
                    p -> p.setString(1, islandId.toString())));
            pool.read(s -> {
                growth.load(s);
                return null;
            });
            assertEquals(2, growth.level(islandId, "size"));

            // Reloading after DB mutation drops stale tiers from memory.
            pool.writeTransactionVoid(s -> s.update("DELETE FROM sky_island_upgrades WHERE island_id=?",
                    p -> p.setString(1, islandId.toString())));
            pool.read(s -> {
                growth.load(s);
                return null;
            });
            assertEquals(0, growth.level(islandId, "size"));

            // Reset clears DB and memory and signals resetSize=true when size tier > 0.
            pool.writeTransactionVoid(s -> s.update(
                    "INSERT INTO sky_island_upgrades(island_id,node_id,tier) VALUES(?,'size',1)",
                    p -> p.setString(1, islandId.toString())));
            pool.read(s -> {
                growth.load(s);
                return null;
            });
            var island = new Island(islandId, UUID.randomUUID(), "home",
                    new Island.Area(0, 0, 32, 5, 31, 80), "classic", 1);
            var change = growth.reset(island);
            assertNotNull(change);
            assertTrue(change.resetSize());
            pool.writeTransactionVoid(change.write());
            change.publish().run();
            assertEquals(0, growth.level(islandId, "size"));

            // When resetKeepsUpgrades=true, reset returns null.
            var keepCfg = UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.parseString(raw.replace("false", "true")));
            cfgRef.set(keepCfg);
            assertNull(growth.reset(island));

            // PURGE removes in-memory tiers and triggers rank rebuild safely.
            pool.writeTransactionVoid(s -> s.update(
                    "INSERT INTO sky_island_upgrades(island_id,node_id,tier) VALUES(?,'members',2)",
                    p -> p.setString(1, islandId.toString())));
            pool.read(s -> {
                growth.load(s);
                return null;
            });
            assertEquals(2, growth.level(islandId, "members"));
            growth.change(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.PURGE, null));
            assertEquals(0, growth.level(islandId, "members"));
        }
    }
}

package com.aether.sky.addon.growth;

import com.aether.sky.api.GameModeProfile;
import java.util.concurrent.atomic.AtomicInteger;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.sky.api.AuditLogService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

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
        assertNull(tree.find("minions"));
        assertNull(tree.find("sell_chests"));
        assertEquals(2, tree.require("coops").base());
        assertEquals("", tree.require("coops").permission());
        assertNull(tree.find("machine_boost"));
        assertEquals(40_000L, tree.require("size").price(2));
        assertEquals(tree.require("size").prices()[2], tree.require("size").price(2));
        assertEquals(100_000_000L, tree.require("bank_capacity_minor").step() * 10);
        assertThrows(IllegalStateException.class, () -> tree.require("island_fly").price(2));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {requires: [b]}\nb: {requires: [a]}")));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {cost: '-1'}")));
    }

    @Test void upgradeNamesUseOneKeyForPermissionsPrerequisitesAndStorage() {
        var tree = UpgradeNode.parse(YamlLoader.parseString("SIZE: {}\nexample:fly: {requires: [aether:SIZE, size]}"));
        assertEquals("size", tree.require("SIZE").id());
        assertEquals(List.of("size"), tree.require("example:fly").requires());
        for (var invalid : List.of("size: {}\naether:size: {}", "fly: {requires: [missing]}", "a".repeat(65) + ": {}")) {
            assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString(invalid)));
        }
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
            var handle = registry(pool);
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

    @Test
    void operatorChangesAreDurableRespectDependenciesAndRejectStaleConfirmation(@TempDir Path dir) {
        var config = UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/upgrades.yml")));
        var id = UUID.randomUUID();
        var island = new Island(id, UUID.randomUUID(), "home", new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        try (var io = new BackgroundIoExecutor("growth-admin", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("admin.db"), "admin"), io)) {
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, id.toString()));
            });
            List<String> history = new ArrayList<>();
            var growth = new Growth(adminService(pool, island, history, 3), registry(pool), () -> config, Runnable::run);
            assertThrows(SkyProblem.class, () -> growth.adjust(island, null, "missing", 1));
            assertThrows(SkyProblem.class, () -> growth.adjust(island, null, "homes", 999));
            assertThrows(SkyProblem.class, () -> growth.adjust(island, null, "warps", 1));
            growth.adjust(island, null, "aether:HOMES", 3).get().join();
            var stale = growth.adjust(island, null, null, 0);
            growth.adjust(island, null, "warps", 2).get().join();
            assertThrows(SkyProblem.class, () -> growth.adjust(island, null, "homes", 0));
            assertThrows(CompletionException.class, () -> stale.get().join());
            assertEquals(2, growth.level(id, "warps"));
            growth.adjust(island, null, "warps", 0).get().join();
            growth.adjust(island, null, "homes", 1).get().join();
            growth.adjust(island, null, "SIZE", 3).get().join();
            assertEquals(17L, growth.rank(id).level());
            assertEquals(17L, growth.top(1).getFirst().level());
            pool.read(s -> {
                growth.load(s);
                return null;
            });
            assertEquals(1, growth.level(id, "homes"));
            assertEquals(3, growth.level(id, "size"));
            growth.adjust(island, null, null, 0).get().join();
            assertEquals(0L, growth.rank(id).level());
            pool.read(s -> {
                growth.load(s);
                return null;
            });
            assertEquals(0, growth.level(id, "homes"));
            assertEquals(0, growth.level(id, "size"));
            assertEquals(List.of("homes 0 -> 3", "warps 0 -> 2", "warps 2 -> 0", "homes 3 -> 1", "size 0 -> 3", "all"), history);
        }
    }

    @Test
    void sizeUsesTheProfileBaselineAndChecksEligibilityAgainAtDelivery(@TempDir Path dir) {
        var cfg = UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/upgrades.yml")));
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "home",
                new Island.Area(0, 0, 32, 7, 9, 80), "classic", 1);
        var size = cfg.nodes().require("size");
        try (var io = new BackgroundIoExecutor("growth-quote", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("quote.db"), "growth"), io)) {
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, island.id().toString()));
            });
            var sky = adminService(pool, island, new ArrayList<>(), 5);
            var growth = new Growth(sky, registry(pool), () -> cfg, Runnable::run);
            assertEquals(7, growth.targetSize(island, size, 1));
            assertEquals(9, growth.targetSize(island, size, 2));
            assertEquals(2, growth.effectiveLimit(island, size));
            assertThrows(SkyProblem.class, () -> growth.targetSize(island, size, 3));
            var checks = new AtomicInteger();
            var denied = growth.purchase(island, island.owner(), size, 1, () -> checks.incrementAndGet() == 1);
            assertThrows(CompletionException.class, denied::join);
            assertEquals(2, checks.get());
            assertEquals(0, growth.level(island.id(), "size"));
            growth.purchase(island, island.owner(), size, 1, () -> true).join();
            assertEquals(1, growth.level(island.id(), "size"));
            assertEquals(7, island.area().sizeChunks());
        }
    }

    @Test
    void reloadRepricesBenefitsWithoutLosingPurchasesOrInvalidatingFreshConfirmations(@TempDir Path dir) {
        var initial = UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/upgrades.yml")));
        var cfg = new AtomicReference<>(initial);
        var id = UUID.randomUUID();
        var island = new Island(id, UUID.randomUUID(), "home", new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        try (var io = new BackgroundIoExecutor("growth-reload", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("reload.db"), "growth"), io)) {
            pool.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                s.update("INSERT INTO sky_islands(id) VALUES(?)", p -> p.setString(1, id.toString()));
            });
            var growth = new Growth(adminService(pool, island, new ArrayList<>(), 3), registry(pool), cfg::get, Runnable::run);
            growth.adjust(island, null, "homes", 3).get().join();
            growth.adjust(island, null, "bank_capacity_minor", 3).get().join();
            var stale = growth.adjust(island, null, "homes", 0);
            cfg.set(UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.parseString("""
                    nodes:
                      homes: {step: 1000000000, limit: 1, points: 5}
                      bank_capacity_minor: {step: 4000000000000000000, limit: 1, points: 6}
                    """)));
            assertThrows(CompletionException.class, () -> stale.get().join());
            var fresh = growth.adjust(island, null, "homes", 0);
            growth.rebuild();
            assertEquals(11L, growth.rank(id).level());
            assertEquals(1_000_000_000, growth.quotaCap(island.region(), "aether:homes"));
            assertEquals(-1, growth.quotaCap(island.region(), "aether:bank_capacity_minor"));
            assertEquals(4_000_000_000_000_000_000L, growth.bonus(id, "bank_capacity_minor"));
            assertEquals(3, growth.level(id, "homes"));
            fresh.get().join();
            assertEquals(0, growth.level(id, "homes"));
            cfg.set(initial);
            assertEquals(30_000_000L, growth.bonus(id, "bank_capacity_minor"));
            assertEquals(9L, growth.rank(id).level());
        }
    }

    private static SharedDatabaseRegistry.Handle registry(DatabasePool pool) {
        return new SharedDatabaseRegistry.Handle() {
            @Override public DatabasePool pool() { return pool; }
            @Override public ResourceScope.Registration registerTable(String t, List<String> d, SqlSession.SqlVoidWork l) { return () -> {}; }
            @Override public String table(String logicalName) { return logicalName; }
        };
    }

    private static SkyService adminService(DatabasePool pool, Island island, List<String> history, int initial) {
        var profile = (GameModeProfile) Proxy.newProxyInstance(GameModeProfile.class.getClassLoader(),
                new Class<?>[]{GameModeProfile.class}, (p, m, a) -> {
                    if (!m.getName().equals("grid")) throw new UnsupportedOperationException(m.getName());
                    return new GameModeProfile.Grid(32, initial, 31, 80);
                });
        var audit = (AuditLogService) Proxy.newProxyInstance(AuditLogService.class.getClassLoader(),
                new Class<?>[]{AuditLogService.class}, (p, m, a) -> {
                    if (!m.getName().equals("recordCustom")) throw new UnsupportedOperationException(m.getName());
                    history.add((String) a[4]);
                    return null;
                });
        return (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (p, m, a) -> switch (m.getName()) {
                    case "islands" -> List.of(island);
                    case "audit" -> audit;
                    case "profile" -> profile;
                    case "exclusive" -> ((Supplier<?>) a[3]).get();
                    case "purchase" -> pool.writeVoidAsync((SqlSession.SqlVoidWork) a[4]);
                    case "changed" -> null;
                    case "exclusiveSystem" -> ((Supplier<?>) a[1]).get();
                    case "expandSystem" -> {
                        assertEquals(9, a[2]);
                        pool.writeTransactionVoid((SqlSession.SqlVoidWork) a[3]);
                        ((Runnable) a[4]).run();
                        yield CompletableFuture.completedFuture(a[0]);
                    }
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}

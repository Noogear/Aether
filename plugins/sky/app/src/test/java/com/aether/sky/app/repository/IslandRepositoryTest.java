package com.aether.sky.app.repository;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.db.UncheckedSqlException;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.permission.PermissionFixture;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class IslandRepositoryTest {
    private final BackgroundIoExecutor io = new BackgroundIoExecutor("islands", 3);
    private final IslandPermissions flags = PermissionFixture.create();
    private SkySchema tables;
    private IslandStore store;
    private IslandRepository repo;

    @BeforeEach void setUp(@TempDir Path folder) {
        tables = new SkySchema(new DatabasePool(DatabaseConfig.sqlite(folder.resolve("repo.db"), "sky"), io));
        tables.migrate();
        tables.db.writeTransactionVoid(s -> flags.persist(tables, s));
        store = new IslandStore(tables, IslandStoreTest.PROFILE);
        repo = new IslandRepository(io, LoggerFactory.getLogger(getClass()), (_, _, _, _) -> {}, store,
                new SkyConfig.Storage(true, 128, 5, 1, 2, 3, 4, 0), flags, new com.aether.sky.app.storage.StorageTransactions((island, op) -> repo.storageDecision(island, op)));
    }

    @AfterEach void close() {
        tables.db.close();
        io.close();
    }

    private void start(int count) {
        tables.db.writeTransactionVoid(s -> {
            store.init(s);
            for (int i = count; i > 0; i--) {
                var view = new Island(new UUID(0, i), UUID.randomUUID(), "test" + i,
                        new Island.Area(i, 0, 32, 3, 31, 80), "classic", 1);
                var data = new IslandData(view, IslandStatus.ACTIVE, i, store.profile.id(), i);
                flags.initialize(data, List.of("sky_islands", "sky_nether"));
                data.meta().put("note", view.name());
                data.homes().put("home", new IslandSpot("sky_islands", i, 80, 0, 0, 0));
                data.coops().put(UUID.randomUUID(), new IslandData.Coop(System.currentTimeMillis() + 86_400_000L, false, "coop", UUID.randomUUID(), 1L, false, false));
                store.insert(s, data);
            }
            repo.start(s);
        });
    }

    @Test void onePassStartupLoadsOnlyTheOrderedCachePrefixAndIndexesEveryPage() {
        int count = SkySchema.ISLAND_BATCH + 129;
        start(count);
        assertEquals(count, repo.directory.all().size());
        for (int n = 1; n <= count; n++) {
            var entry = repo.directory.entry(new UUID(0, n));
            assertEquals(n <= 128, entry.hot() != null);
            assertSame(entry.island(), repo.directory.member(entry.island().owner()));
            if (n <= 128) {
                assertSame(entry.hot(), repo.load(entry).join());
                assertEquals(n, entry.hot().homes().get("home").x());
                assertEquals("test" + n, entry.hot().meta().get("note"));
            }
        }
        assertEquals("test" + count, repo.load(new UUID(0, count)).join().meta().get("note"));
        assertEquals(count, repo.expires.due(Long.MAX_VALUE).size());
    }

    @Test void decodedSetsShareValuesButAnEditCannotMutateAnotherIsland() {
        start(2);
        var a = repo.cached(new UUID(0, 1));
        var b = repo.cached(new UUID(0, 2));
        var original = a.templates();
        assertSame(original, b.templates());
        assertThrows(UnsupportedOperationException.class, () -> original.remove("member"));
        assertThrows(UnsupportedOperationException.class, () -> original.entrySet().iterator().next().setValue(a.requireTemplate("coop")));
        var next = a.copy();
        assertSame(original, next.templates());
        next.deleteTemplate("builder");
        assertTrue(a.templates().containsKey("builder"));
        assertSame(b.requireTemplate("member"), next.requireTemplate("member"));
        repo.save(a, next, null, null).join();
        assertTrue(b.templates().containsKey("builder"));
        var loaded = tables.db.readSnapshot(s -> store.load(s, a.id()));
        assertFalse(loaded.templates().containsKey("builder"));
        assertSame(loaded.requireTemplate("manager"), b.requireTemplate("manager"));
        assertEquals(original, tables.db.readSnapshot(s -> store.load(s, b.id())).templates());
    }

    @Test void laterPagesStayOnTheRegistrySnapshotWhileANewRevisionCommits() {
        int count = SkySchema.ISLAND_BATCH + 1;
        start(count);
        var id = new UUID(0, count);
        var data = repo.load(id).join();
        var previous = flags.requireLive();
        var next = data.copy();
        next.rename("later");
        var prepared = tables.db.readSnapshot(s -> {
            var policy = flags.preparePolicy(previous.files(), tables, s);
            repo.save(data, next, null, null).orTimeout(10, TimeUnit.SECONDS).join();
            return repo.prepare(s, policy);
        });
        assertThrows(SkyProblem.class, () -> repo.install(previous, prepared));
        assertSame(previous, flags.requireLive());
        assertEquals("later", repo.directory.get(id).name());
    }

    private IslandGridDirectory.Index candidate() {
        var parsed = PermissionPolicyConfig.parse(YamlLoader.parseString("custom-flags: {extra: {parent: build}}"),
                new ConfigDiagnostics());
        var files = new IslandPermissions.PolicyFiles(parsed, ProtectionRuleConfig.standard());
        return tables.db.readSnapshot(s -> repo.prepare(s, flags.preparePolicy(files, tables, s)));
    }

    private Integer extraId() {
        return tables.db.readSnapshot(s -> s.queryOne("SELECT id FROM " + tables.permissions + " WHERE key_str='extra'",
                SqlSession.ParamBinder.NONE, row -> row.getInt(1)));
    }

    @Test void concurrentAndStaleCandidatesNeverPersistIds() {
        start(1);
        var previous = flags.requireLive();
        var candidate = candidate();
        var old = repo.cached(new UUID(0, 1));
        var next = old.copy();
        next.rename("changed");
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var save = repo.save(old, next, null, null, _ -> {
            started.complete(null);
            release.orTimeout(10, TimeUnit.SECONDS).join();
        }, () -> {});
        try {
            started.orTimeout(10, TimeUnit.SECONDS).join();
            assertThrows(SkyProblem.class, () -> repo.install(previous, candidate));
        } finally {
            release.complete(null);
        }
        save.join();
        assertThrows(SkyProblem.class, () -> repo.install(previous, candidate));
        assertNull(extraId());
        assertSame(previous, flags.requireLive());
        assertSame(next, repo.cached(next.id()));
    }

    @Test void failedDurabilityLeavesThePreviousIndexAndReleasesTheWriter() {
        start(1);
        var previous = flags.requireLive();
        var candidate = candidate();
        var id = new UUID(0, 1);
        var original = repo.directory.entry(id);
        tables.db.writeTransactionVoid(s -> s.execute("CREATE TRIGGER fail_ids BEFORE INSERT ON " + tables.permissions
                + " BEGIN SELECT RAISE(ABORT,'rejected'); END"));
        assertThrows(UncheckedSqlException.class, () -> repo.install(previous, candidate));
        assertNull(extraId());
        assertSame(previous, flags.requireLive());
        assertSame(original, repo.directory.entry(id));
        tables.db.writeTransactionVoid(s -> s.execute("DROP TRIGGER fail_ids"));
        repo.directory.setFrozen(id, true);
        repo.install(previous, candidate);
        assertEquals(flags.id("extra"), extraId());
        var current = repo.directory.entry(id);
        assertSame(original.hot(), current.hot());
        assertTrue(current.frozen());
        assertSame(original.island(), current.island());
        assertNotSame(original.access(), current.access());
        repo.directory.setFrozen(id, false);
        var edit = current.hot().copy();
        edit.homes().clear();
        repo.save(current.hot(), edit, null, null).join();
        assertTrue(tables.db.readSnapshot(s -> store.load(s, id)).homes().isEmpty());
    }

    @Test void editingOnlyPermissionsDoesNotRewriteHomesOrAcceptMissingTemplates() {
        start(1);
        var id = new UUID(0, 1);
        var old = repo.cached(id);
        var next = old.copy();
        next.deleteTemplate("builder");
        tables.db.writeTransactionVoid(s -> s.execute("CREATE TRIGGER no_homes BEFORE UPDATE OF homes_blob ON "
                + tables.islands + " BEGIN SELECT RAISE(ABORT,'rewrote homes'); END"));
        repo.save(old, next, null, null).join();
        var read = tables.db.readSnapshot(s -> store.load(s, id));
        assertEquals(old.homes(), read.homes());
        assertEquals(next.templates(), read.templates());
        tables.db.writeTransactionVoid(s -> s.execute("DELETE FROM " + tables.templates));
        assertThrows(IllegalStateException.class, () -> tables.db.readSnapshot(s -> store.load(s, id)));
        assertThrows(IllegalStateException.class, this::candidate);
    }
}

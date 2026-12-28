package com.aether.sky.app.repository;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.db.UncheckedSqlException;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.IslandAccessSnapshot;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.permission.PermissionFixture;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.snapshot.IslandSnapshots;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.SpiralGrid;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

final class IslandStoreTest {
    @TempDir Path folder;

    static final GameModeProfile PROFILE = new GameModeProfile() {
        public String id() { return "test"; }
        public Grid grid() { return new Grid(32, 3, 31, 80); }
        public List<Dimension> dimensions() { return List.of(); }
        public List<Blueprint> blueprints() { return List.of(); }
        public CompletableFuture<ChunkTemplate> template(String id, World.Environment env) { throw new AssertionError(); }
        @Override public CompletableFuture<ChunkTemplate> customIslandTemplate(World.Environment env) { throw new AssertionError(); }
    };

    @Test
    void expansionAndAddonUpdatesShareTheVersionedIslandTransaction() {
        try (var io = new BackgroundIoExecutor("sky-upgrade", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("growth.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, PROFILE);
            var flags = PermissionFixture.create();
            UUID owner = UUID.randomUUID();
            var id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                s.execute("CREATE TABLE upgrades(tier INT NOT NULL)");
                return store.reserve(s, store.candidate(s, 1), owner, "A", "classic", flags, List.of("sky_islands"));
            });
            var old = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            var failed = old.copy();
            failed.resize(old.area().resize(5));
            var resize = com.aether.sky.api.SkyEvents.Changed.Kind.RESIZE;
            assertThrows(java.util.concurrent.CompletionException.class, () -> db.writeVoidAsync(tx -> store.commit(tx, old, failed, owner, resize, s -> {
                s.execute("INSERT INTO upgrades VALUES(1)");
                throw new IllegalStateException("delivery failed");
            })).join());
            assertEquals(old.view(), db.read(s -> store.load(s, id)).view());
            var next = old.copy();
            next.resize(old.area().resize(5));
            db.writeVoidAsync(tx -> store.commit(tx, old, next, owner, resize, s -> s.execute("INSERT INTO upgrades VALUES(1)"))).join();
            assertEquals(next.view(), db.read(s -> store.load(s, id)).view());
            Integer tiers = db.read(s -> s.queryOne("SELECT COUNT(*) FROM upgrades", SqlSession.ParamBinder.NONE, r -> r.getInt(1)));
            db.writeTransactionVoid(s -> s.execute("UPDATE " + schema.islands + " SET size_chunks=32,max_size_chunks=32"));
            var grandfathered = db.read(s -> store.load(s, id)).area();
            assertEquals(32, grandfathered.sizeChunks());
            assertEquals(32, grandfathered.maxSizeChunks());
            assertEquals(1, tiers);
        }
    }

    @Test
    void activeUniquenessRecoveryVersioningAndCascades() {
        try (var io = new BackgroundIoExecutor("sky-test", 4);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            t.migrate();
            assertEquals(16, t.all().size());
            var store = new IslandStore(t, PROFILE);
            var flags = PermissionFixture.create();
            db.writeTransactionVoid(s -> {
                store.init(s);
                flags.persist(t, s);
            });
            UUID owner = UUID.randomUUID();
            List<String> worlds = List.of("sky_islands", "sky_nether");
            UUID a = db.writeTransaction(s -> store.reserve(s, store.candidate(s, 1), owner, "A", "classic", flags, worlds));
            assertThrows(UncheckedSqlException.class, () -> db.writeTransaction(s -> store.reserve(s, store.candidate(s, 1), owner, "B", "classic", flags, worlds)));
            var creating = db.read(s -> store.load(s, a));
            var active = transition(store, creating, IslandStatus.ACTIVE);
            assertThrows(IllegalStateException.class, () -> transition(store, creating, IslandStatus.ACTIVE));
            var removed = transition(store, active, IslandStatus.SOFT_DELETED);
            UUID b = db.writeTransaction(s -> store.reserve(s, store.candidate(s, 1), owner, "B", "classic", flags, worlds));
            assertThrows(UncheckedSqlException.class, () -> transition(store, removed, IslandStatus.ACTIVE));
            var retiring = transition(store, db.read(s -> store.load(s, b)), IslandStatus.DELETING);
            db.writeTransactionVoid(s -> store.recycle(s, retiring, owner, true));
            Integer purgeAudits = db.read(s -> s.queryOne(
                    "SELECT COUNT(*) FROM " + t.audit + " WHERE island_id=? AND action='PURGE' AND actor_uuid=?",
                    p -> p.setString(1, b.toString()).setString(2, owner.toString()), r -> r.getInt(1)));
            assertEquals(1, purgeAudits);
            for (String table : List.of(t.templates, t.members, t.coops, t.meta, t.bans, t.worldAccess, t.worldMembers)) {
                Integer count = db.read(s -> s.queryOne("SELECT COUNT(*) FROM " + table + " WHERE island_id=?",
                        p -> p.setString(1, b.toString()), r -> r.getInt(1)));
                assertEquals(0, count);
            }
            var restored = transition(store, removed, IslandStatus.ACTIVE);
            assertTrue(restored.members().containsKey(owner));
            // Recycled slot must remain unavailable (cleaned=0) until physical drain confirms it clean.
            UUID uncleanedCheck = db.writeTransaction(s -> store.reserve(s, store.candidate(s, 1), UUID.randomUUID(), "U", "classic", flags, worlds));
            assertNotEquals(retiring.slot(), db.read(s -> store.load(s, uncleanedCheck)).slot());
            db.writeTransactionVoid(s -> s.update("UPDATE " + t.recycled + " SET cleaned=1 WHERE game_mode=? AND spiral_index=?",
                    p -> p.setString(1, PROFILE.id()).setLong(2, retiring.slot())));
            UUID c = db.writeTransaction(s -> store.reserve(s, store.candidate(s, 1), UUID.randomUUID(), "C", "classic", flags, worlds));
            assertEquals(retiring.slot(), db.read(s -> store.load(s, c)).slot());
            var blocked = UUID.randomUUID();
            db.writeTransactionVoid(s -> s.update("INSERT INTO " + t.bans + "(island_id,player_uuid) VALUES(?,?)",
                    p -> p.setString(1, a.toString()).setString(2, blocked.toString())));
            var directory = new IslandGridDirectory(store.grid, flags);
            db.read(s -> {
                store.scanActive(s, 0, directory::index);
                return null;
            });
            directory.publish();
            assertTrue(directory.members(a).contains(owner));
            assertThrows(UnsupportedOperationException.class, () -> directory.members(a).clear());
            assertTrue(directory.banned(a, blocked));
            assertFalse(directory.banned(a, owner));
            assertNull(directory.requireActive(restored.view()).hot());
            assertTrue(directory.locked(a, 0));
            long lastActivity = directory.lastActiveAt(a);
            assertFalse(directory.touch(a, lastActivity + 1));
            assertTrue(directory.touch(a, lastActivity + 240_000));
            assertFalse(directory.touch(a, lastActivity));
            var cold = directory.entry(a);
            for (int i = 0; i < worlds.size(); i++) {
                assertEquals(flags.allowed(restored, worlds.get(i), owner, "water_flow"),
                        cold.access().rule(i, flags.id("water_flow")));
                assertEquals(restored.world(worlds.get(i)).locked(), cold.access().locked(i));
            }
            assertNull(directory.entry(a).hot());
            var members = restored.members().keySet();
            directory.update(restored, members, new IslandAccessSnapshot(restored, flags.requireLive()));
            assertFalse(directory.banned(a, blocked));
            assertEquals(restored.view(), directory.member(owner));
            assertNull(directory.at(retiring.area().anchorX(), retiring.area().anchorZ()));
            assertEquals(restored.view(), directory.at(restored.area().minX(), restored.area().maxZ()));
            assertNull(directory.at(restored.area().minX() - 1, restored.area().maxZ()));
            assertEquals(1, db.<Integer>read(s -> s.queryOne("SELECT COUNT(*) FROM sky_grid_state", SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
        }
    }

    private static IslandData transition(IslandStore store, IslandData data, IslandStatus status) {
        var next = data.copy();
        next.transition(status);
        store.t.db.writeTransactionVoid(s -> store.update(s, data, next));
        return next;
    }

    @Test
    void obsoletePermissionTableIsRejectedWithoutChangingItsRows() {
        try (var io = new BackgroundIoExecutor("sky-schema", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("obsolete.db"), "sky"), io)) {
            var tables = new SkySchema(db);
            db.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE " + tables.permissions + " (kind TEXT, key_str TEXT, id INT)");
                s.execute("INSERT INTO " + tables.permissions + " VALUES('permission','sky_bank:spend',42)");
            });
            var flags = PermissionFixture.create();
            var error = assertThrows(UncheckedSqlException.class, () -> db.writeTransactionVoid(s -> flags.persist(tables, s)));
            assertTrue(error.getCause().getMessage().contains("parent_key"));
            assertEquals(List.of(42), db.read(s -> s.queryList("SELECT id FROM " + tables.permissions,
                    SqlSession.ParamBinder.NONE, row -> row.getInt(1))));
        }
    }

    @Test
    void templatesRoundTripInAllReadPathsAndRollBackWithMembership() {
        try (var io = new BackgroundIoExecutor("sky-template", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("templates.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var store = new IslandStore(t, PROFILE);
            var flags = PermissionFixture.create();
            UUID id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(t, s);
                return store.reserve(s, store.candidate(s, 1), UUID.randomUUID(), "A", "classic", flags, List.of("sky_islands", "sky_nether"));
            });
            var bits = TriStateBitSet.EMPTY.with(flags.id("container"), TriStateBitSet.Value.ALLOW);
            var initial = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            var player = UUID.randomUUID();
            var value = new PermissionTemplate("builder", 200, TriStateBitSet.EMPTY, java.util.Map.of("sky_nether", bits));
            var draft = initial.copy();
            draft.putTemplate("base", value);
            draft.members().put(player, new IslandData.Member("base", TriStateBitSet.EMPTY));
            db.writeTransactionVoid(s -> store.update(s, initial, draft));
            var failed = draft.copy();
            failed.deleteTemplate("base");
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> {
                store.update(s, draft, failed);
                throw new IllegalStateException("abort");
            }));
            var copies = new java.util.ArrayList<IslandData>();
            db.readSnapshot(s -> {
                copies.add(store.load(s, id));
                store.scanActive(s, 1, (data, _) -> copies.add(data));
                store.scanActive(s, 0, (data, _) -> copies.add(data));
                return null;
            });
            assertEquals(3, copies.size());
            for (var loaded : copies) {
                assertEquals(value, loaded.requireTemplate("base"));
                assertEquals("base", loaded.template(player));
                var access = new IslandAccessSnapshot(loaded, flags.requireLive());
                assertTrue(access.allowed(player, 1, "container"));
                assertFalse(access.allowed(player, 0, "container"));
            }
            var edited = draft.copy();
            edited.deleteTemplate("base");
            db.writeTransactionVoid(s -> store.update(s, draft, edited));
            var after = db.read(s -> store.load(s, id));
            assertFalse(after.templates().containsKey("base"));
            assertEquals("member", after.template(player));
        }
    }

    @Test
    void missingWorldAccessAbortsBothLoadPaths() {
        try (var io = new BackgroundIoExecutor("sky-world", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("world.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, PROFILE);
            var flags = PermissionFixture.create();
            UUID id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                return store.reserve(s, store.candidate(s, 1), UUID.randomUUID(), "A", "classic", flags, List.of("sky_islands"));
            });
            transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            db.writeTransactionVoid(s -> s.execute("DELETE FROM " + schema.worldAccess));
            assertThrows(IllegalStateException.class, () -> db.read(s -> store.load(s, id)));
            assertThrows(IllegalStateException.class, () -> db.readSnapshot(s -> {
                store.scanActive(s, 1, (_, _) -> fail("Invalid island was published"));
                return null;
            }));
        }
    }

    @Test
    void presetsAndIndividualOverrides() {
        try (var io = new BackgroundIoExecutor("sky-perms", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("flags.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var store = new IslandStore(t, PROFILE);
            var flags = PermissionFixture.create();
            UUID id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(t, s);
                return store.reserve(s, store.candidate(s, 1), UUID.randomUUID(), "A", "classic", flags, List.of("sky_islands"));
            });
            var data = db.read(s -> store.load(s, id));
            var guest = UUID.randomUUID();
            assertFalse(flags.mayEnter(data, "sky_islands", guest));
            flags.preset(data, "sky_islands", "market");
            assertTrue(flags.mayEnter(data, "sky_islands", guest));
            assertTrue(flags.allowed(data, "sky_islands", guest, "trade"));
            assertFalse(flags.allowed(data, "sky_islands", guest, "container"));
            assertFalse(flags.allowed(data, "sky_islands", guest, "egg"));
            flags.preset(data, "sky_islands", "PRIVATE");
            assertFalse(flags.mayEnter(data, "sky_islands", guest));
            assertEquals("private", data.world("sky_islands").preset());
            data.members().put(guest, new IslandData.Member("member", TriStateBitSet.EMPTY));
            assertFalse(flags.allowed(data, "sky_islands", guest, "spawner"));
            assertTrue(flags.allowed(data, "sky_islands", guest, "break"));
            data.world("sky_islands").members().put(guest, TriStateBitSet.EMPTY.with(flags.id("spawner"), TriStateBitSet.Value.ALLOW));
            assertTrue(flags.allowed(data, "sky_islands", guest, "spawner"));
            assertFalse(flags.allowedIsland(data, guest, "upgrade"));
            assertEquals("lock", PermissionScope.of(flags, data, "sky_islands", "visitor").explain(flags.requireFlag("break")).conflict());
            var denied = TriStateBitSet.EMPTY.with(flags.id("spawner"), TriStateBitSet.Value.ALLOW).with(flags.id("build"), TriStateBitSet.Value.DENY);
            data.putTemplate("builder", new PermissionTemplate("builder", 101, TriStateBitSet.EMPTY,
                    java.util.Map.of("sky_islands", denied)));
            data.members().put(guest, new IslandData.Member("builder", TriStateBitSet.EMPTY));
            data.world("sky_islands").members().remove(guest);
            assertEquals("build", PermissionScope.of(flags, data, "sky_islands", "builder").explain(flags.requireFlag("spawner")).conflict());
            assertEquals("build", PermissionScope.of(flags, data, "sky_islands", guest.toString()).explain(flags.requireFlag("spawner")).conflict());
            assertFalse(flags.allowed(data, "sky_islands", guest, "spawner"));
            data.world("sky_islands").members().put(guest, TriStateBitSet.EMPTY.with(flags.id("build"), TriStateBitSet.Value.ALLOW));
            assertEquals("", PermissionScope.of(flags, data, "sky_islands", guest.toString()).explain(flags.requireFlag("spawner")).conflict());
            assertTrue(flags.allowed(data, "sky_islands", guest, "spawner"));
        }
    }

    @Test
    void oldLoadAndEvictionCannotOverwriteNewIslandRevision() {
        var flags = PermissionFixture.loaded(folder);
        var directory = new IslandGridDirectory(new SpiralGrid(32, 15), flags);
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo",
                new Island.Area(0, 0, 32, 3, 15, 80), "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 0, "sky", 0);
        directory.index(data, false);
        directory.publish();
        directory.attach(island, data);
        var before = directory.atEntry(0, 0);
        assertSame(island, before.island());
        directory.setFrozen(island.id(), true);
        assertTrue(directory.entry(island.id()).frozen());
        directory.setFrozen(island.id(), false);
        var next = data.copy();
        next.advanceVersion();
        next.resize(data.area().resize(5));
        var members = next.members().keySet();
        directory.update(next, members, directory.project(data, next));
        assertNotSame(before.island(), directory.entry(island.id()).island());
        assertThrows(com.aether.sky.api.SkyProblem.class, () -> directory.requireMembers(island));
        directory.evict(island.id(), data);
        assertThrows(com.aether.sky.api.SkyProblem.class, () -> directory.attach(island, data));
        assertSame(data, before.hot());
        assertSame(next, directory.atEntry(42, 0).hot());
        directory.evict(island.id(), next);
        assertNull(directory.atEntry(0, 0).hot());
        var cold = directory.entry(island.id());
        directory.attach(next.view(), next.copy());
        assertSame(cold.island(), directory.entry(island.id()).island());
        directory.evict(island.id(), next);
        assertNotNull(directory.entry(island.id()).hot());
    }

    @Test
    void blockAndChunkQueriesAgreeAcrossNegativeBoundariesAndGridGaps() {
        var flags = PermissionFixture.loaded(folder);
        for (int spacing : List.of(3, 4, 31, 32)) {
            for (int size = 1; size <= spacing; size++) {
                var directory = new IslandGridDirectory(new SpiralGrid(spacing, spacing), flags);
                var area = new Island.Area(-2, 1, spacing, size, spacing, 80);
                var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo", area, "classic", 1);
                directory.index(new IslandData(island, IslandStatus.ACTIVE, 0, "sky", 0), false);
                directory.publish();
                var entry = directory.entry(island.id());
                for (int x = area.minX() - 1; x <= area.maxX() + 1; x++) {
                    for (int z : new int[]{area.minZ() - 1, area.minZ(), area.maxZ(), area.maxZ() + 1}) {
                        var expected = area.contains(x, z) ? entry : null;
                        assertSame(expected, directory.atEntry(x, z));
                        assertSame(expected, directory.atChunk(x >> 4, z >> 4));
                    }
                }
            }
        }
    }

    @Test
    void gridDirectoryEntryFreezePow2AndNonPow2Work() {
        for (int spacing : List.of(32, 30)) {
            SpiralGrid grid = new SpiralGrid(spacing, 15);
            var flags = PermissionFixture.loaded(folder);
            IslandGridDirectory dir = new IslandGridDirectory(grid, flags);
            UUID id = UUID.randomUUID();
            UUID owner = UUID.randomUUID();
            Island island = new Island(id, owner, "demo",
                    new Island.Area(1, -1, spacing, 3, 15, 80), "classic", 1);
            IslandData data = new IslandData(island, IslandStatus.ACTIVE, 0, "sky", 0);
            flags.initialize(data, List.of("sky_islands"));
            dir.index(data, false);
            IslandGridDirectory.Entry entry = dir.entry(id);
            dir.publish();
            assertSame(entry, dir.atEntry(island.area().anchorX(), island.area().anchorZ()));
            assertSame(entry, dir.entry(id));
            assertFalse(dir.entry(id).frozen());
            dir.setFrozen(id, true);
            assertTrue(dir.atEntry(island.area().anchorX(), island.area().anchorZ()).frozen());
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> dir.requireActive(island));
            dir.setFrozen(id, false);
            assertFalse(dir.entry(id).frozen());
            assertSame(dir.members(id), dir.requireMembers(island));
            assertTrue(dir.track(owner, id));
            assertEquals(java.util.Set.of(id), dir.occupiedIslands());
            assertEquals(id, dir.position(owner));
            dir.track(owner, id);
            assertEquals(List.of(owner), dir.onlinePlayersOnIsland(id));
            assertTrue(dir.track(owner, null));
            assertTrue(dir.occupiedIslands().isEmpty());
            assertNull(dir.position(owner));

            dir.track(owner, id);
            dir.attach(island, data);
            var pending = data.copy();
            pending.transition(IslandStatus.MUTATING);
            dir.update(pending, data.members().keySet(), dir.project(data, pending));
            dir.setFrozen(id, false);
            assertFalse(dir.active(id));
            assertTrue(dir.all().isEmpty());
            entry = dir.atEntry(island.area().anchorX(), island.area().anchorZ());
            assertTrue(entry.frozen());
            assertNull(entry.hot());
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> dir.attach(pending.view(), data));
            assertEquals(island, dir.member(owner));
            assertEquals(java.util.Set.of(owner), dir.members(id));
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> dir.requireMembers(island));
            assertNull(dir.position(owner));
            assertFalse(dir.track(owner, id));
            assertTrue(dir.occupiedIslands().isEmpty());
            assertNull(dir.position(owner));

            var restored = pending.copy();
            restored.transition(IslandStatus.ACTIVE);
            dir.update(restored, pending.members().keySet(), dir.project(pending, restored));
            assertEquals(1, dir.all().size());
            assertTrue(dir.entry(id).frozen());
            dir.setFrozen(id, false);
            assertTrue(dir.active(id));
            var removed = restored.copy();
            removed.transition(IslandStatus.SOFT_DELETED);
            dir.update(removed, restored.members().keySet(), dir.project(restored, removed));
            assertNull(dir.entry(id));
            assertNull(dir.member(owner));
            assertTrue(dir.members(id).isEmpty());
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> dir.requireMembers(island));
            assertTrue(dir.all().isEmpty());
        }
    }

    @Test
    void quarantinedIslandsLockedMembershipSilentAbortAndSnapshotOrderWork() {
        assertTrue(IslandSnapshots.compareSnapshotNames("1735278826000-10", "1735278826000-2") < 0);
        assertTrue(IslandSnapshots.compareSnapshotNames("1735278826001-1", "1735278826000-99") < 0);
        try (var io = new BackgroundIoExecutor("sky-quarantine", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("quarantine.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var store = new IslandStore(t, PROFILE);
            var flags = PermissionFixture.create();
            db.writeTransactionVoid(s -> {
                store.init(s);
                flags.persist(t, s);
            });
            UUID owner = UUID.randomUUID();
            UUID id = db.writeTransaction(s -> store.reserve(s, store.candidate(s, 1), owner, "Q", "classic", flags, List.of("sky_islands")));
            var creating = db.read(s -> store.load(s, id));
            var quarantined = transition(store, creating, IslandStatus.QUARANTINED);
            assertTrue(Boolean.TRUE.equals(db.read(s -> store.hasLockedMembership(s, owner))));
            var listed = db.read(store::quarantined);
            assertEquals(1, listed.size());
            assertEquals(IslandStatus.QUARANTINED, listed.getFirst().status());

            var retiring = transition(store, quarantined, IslandStatus.DELETING);
            assertFalse(Boolean.TRUE.equals(db.read(s -> store.hasLockedMembership(s, owner))));
            assertEquals(IslandStatus.DELETING, db.read(store::quarantined).getFirst().status());
            db.writeTransactionVoid(s -> store.recycle(s, retiring, null, false));
            assertTrue(db.read(store::quarantined).isEmpty());
            Integer auditCount = db.read(s -> s.queryOne("SELECT COUNT(*) FROM " + t.audit + " WHERE island_id=?",
                    p -> p.setString(1, id.toString()), r -> r.getInt(1)));
            assertEquals(0, auditCount);
        }
    }

    @Test
    void permanentCoopsSurviveRestartUnlessBoundToAnOnlineOwnerOrTeam() {
        try (var io = new BackgroundIoExecutor("sky-grants", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("grants.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, PROFILE);
            var flags = PermissionFixture.create();
            var owner = UUID.randomUUID();
            UUID id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                return store.reserve(s, store.candidate(s, 1), owner, "A", "classic", flags, List.of("sky_islands"));
            });
            var old = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            var next = old.copy();
            var permanent = UUID.randomUUID();
            next.coops().put(permanent, new IslandData.Coop(Long.MAX_VALUE, false, "coop", owner, 7, false, false));
            next.coops().put(UUID.randomUUID(), new IslandData.Coop(Long.MAX_VALUE, false, "coop", null, 0, true, false));
            next.coops().put(UUID.randomUUID(), new IslandData.Coop(Long.MAX_VALUE, false, "coop", owner, 11, false, true));
            next.bans().add(UUID.randomUUID());
            db.writeTransactionVoid(s -> store.commit(s, old, next, owner, com.aether.sky.api.SkyEvents.Changed.Kind.TEAM, tx -> {}));
            var loaded = db.read(s -> store.load(s, id));
            try (var audit = new com.aether.sky.app.storage.SkyAudit(schema, io, ex -> { throw new AssertionError(ex); })) {
                var grants = audit.recent(permanent, 10).join();
                assertEquals(1, grants.size());
                assertEquals("COOP_GRANT", grants.getFirst().action());
                assertEquals(owner, grants.getFirst().actor());
                assertEquals(permanent, grants.getFirst().target());
                assertEquals(4, audit.recent(owner, 10).join().size());
                var action = net.kyori.adventure.key.Key.key("test", "change");
                audit.recordCustom(id, null, permanent, action, "details");
                assertTrue(audit.recent(permanent, 10).join().stream()
                        .anyMatch(e -> e.action().equals("test:change") && e.actor() == null && e.detail().equals("details")));
                assertThrows(IllegalArgumentException.class, () -> audit.recordCustom(id, null, null, action, "x".repeat(1025)));
                assertThrows(IllegalArgumentException.class, () -> audit.recent(owner, 101));
            }
            assertEquals(next.coops(), loaded.coops());
            assertTrue(loaded.members().get(owner).joinedAt() > 0);
            Long banned = db.read(s -> s.queryOne("SELECT banned_at FROM " + schema.bans, SqlSession.ParamBinder.NONE, r -> r.getLong(1)));
            assertTrue(banned > 0);
            db.writeTransactionVoid(store::init);
            assertEquals(java.util.Map.of(permanent, next.coops().get(permanent)), db.read(s -> store.load(s, id)).coops());
        }
    }

    @Test void staleSlotAndActivityStampsSurviveLifecycleTransitions() {
        try (var io = new BackgroundIoExecutor("sky-retention", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("retention.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, PROFILE);
            var flags = PermissionFixture.create();
            UUID owner = UUID.randomUUID();
            var worlds = List.of("sky_islands");
            var slot = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                return store.candidate(s, 4);
            });
            assertEquals(4, slot.index());
            UUID id = db.writeTransaction(s -> store.reserve(s, slot, owner, "A", "classic", flags, worlds));
            assertNull(db.writeTransaction(s -> store.reserve(s, slot, UUID.randomUUID(), "B", "classic", flags, worlds)));
            assertEquals(5, db.read(s -> store.candidate(s, 1)).index());
            var active = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            var changed = active.copy();
            changed.describe("<gold>test</gold>");
            var a = active.area();
            changed.resize(new Island.Area(a.gridX(), a.gridZ(), a.spacing(), a.sizeChunks(), 9, a.baseY()));
            db.writeTransactionVoid(s -> store.update(s, active, changed));
            var read = db.read(s -> store.load(s, id));
            assertEquals(9, read.area().maxSizeChunks());
            assertEquals(changed.description(), read.description());
            transition(store, read, IslandStatus.SOFT_DELETED);
            assertTrue(deletedAt(store, id) > 0);
            db.writeTransactionVoid(s -> s.update("UPDATE " + schema.islands + " SET last_active_at=1 WHERE id=?",
                    p -> p.setString(1, id.toString())));
            var restored = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            assertEquals(0L, deletedAt(store, id));
            assertTrue(restored.lastActiveAt() > 1);
            assertEquals(restored.lastActiveAt(), db.read(s -> store.load(s, id)).lastActiveAt());
        }
    }

    private static long deletedAt(IslandStore store, UUID id) {
        return store.t.db.read(s -> s.queryOne("SELECT deleted_at FROM " + store.t.islands + " WHERE id=?",
                p -> p.setString(1, id.toString()), r -> r.getLong(1)));
    }

    @Test void failedSoftDeleteCommitLeavesOnlyTheDurableSettlementForRestart() {
        var file = folder.resolve("settlement.db");
        UUID owner = UUID.randomUUID();
        UUID id;
        long revision;
        try (var io = new BackgroundIoExecutor("sky-retire", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(file, "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, PROFILE);
            var flags = PermissionFixture.create();
            id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                return store.reserve(s, store.candidate(s, 1), owner, "A", "classic", flags, List.of("sky_islands"));
            });
            var active = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            var mutation = transition(store, active, IslandStatus.MUTATING);
            var staged = mutation.copy();
            staged.meta().put("$liquidation", owner + ":delete:coins:500:refund");
            staged.transition(IslandStatus.SETTLING);
            db.writeTransactionVoid(s -> store.update(s, mutation, staged));
            revision = staged.version();
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> {
                var next = staged.copy();
                next.transition(IslandStatus.SOFT_DELETED);
                store.update(s, staged, next);
                throw new IllegalStateException("simulated interruption after ledger confirmation");
            }));
        }
        try (var io = new BackgroundIoExecutor("sky-resume", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(file, "sky"), io)) {
            var store = new IslandStore(new SkySchema(db), PROFILE);
            db.writeTransactionVoid(store::init);
            assertEquals(List.of(id), db.read(store::pendingRetirements));
            assertTrue(db.read(store::unfinished).isEmpty());
            var staged = db.read(s -> store.load(s, id));
            assertEquals(revision, staged.version());
            assertEquals(owner + ":delete:coins:500:refund", staged.meta().get("$liquidation"));
            assertThrows(IllegalStateException.class, () -> staged.transition(IslandStatus.ACTIVE));
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> db.read(s -> store.purgeTarget(s, id)));
            var deleted = transition(store, staged, IslandStatus.SOFT_DELETED);
            var confirmed = db.read(s -> store.purgeTarget(s, id));
            assertEquals(deleted.view(), confirmed);
            var restored = transition(store, deleted, IslandStatus.ACTIVE);
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> db.read(s -> store.purgeTarget(s, id)));
            var again = transition(store, restored, IslandStatus.SOFT_DELETED);
            assertNotEquals(confirmed, db.read(s -> store.purgeTarget(s, id)));
            assertTrue(db.read(store::pendingRetirements).isEmpty());
            var purge = transition(store, again, IslandStatus.DELETING);
            assertEquals(List.of(id), db.read(store::pendingRetirements));
            db.writeTransactionVoid(s -> store.recycle(s, purge, owner, true));
            assertTrue(db.read(store::pendingRetirements).isEmpty());
        }
    }
}

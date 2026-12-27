package com.aether.sky.app;

import com.aether.sky.app.storage.SkySchema;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.db.UncheckedSqlException;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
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

    private static final GameModeProfile PROFILE = new GameModeProfile() {
        public String id() { return "test"; }
        public Grid grid() { return new Grid(32, 3, 31, 80); }
        public List<Dimension> dimensions() { return List.of(); }
        public List<Blueprint> blueprints() { return List.of(); }
        public CompletableFuture<ChunkTemplate> template(String id, World.Environment env) { throw new AssertionError(); }
    };

    @Test
    void expansionAndAddonUpdatesShareTheVersionedIslandTransaction() {
        try (var io = new BackgroundIoExecutor("sky-upgrade", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("growth.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, PROFILE);
            var flags = new IslandPermissions();
            UUID owner = UUID.randomUUID();
            var id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                s.execute("CREATE TABLE upgrades(tier INT NOT NULL)");
                return store.reserve(s, owner, "A", "classic", flags, List.of("sky_islands"));
            });
            var old = transition(store, db.read(s -> store.load(s, id)), IslandStatus.ACTIVE);
            var failed = old.copy();
            failed.area = old.area.resize(5);
            var resize = com.aether.sky.api.SkyEvents.Changed.Kind.RESIZE;
            assertThrows(java.util.concurrent.CompletionException.class, () -> store.commit(old, failed, owner, resize, s -> {
                s.execute("INSERT INTO upgrades VALUES(1)");
                throw new IllegalStateException("delivery failed");
            }).join());
            assertEquals(old.view(), db.read(s -> store.load(s, id)).view());
            var next = old.copy();
            next.area = old.area.resize(5);
            store.commit(old, next, owner, resize, s -> s.execute("INSERT INTO upgrades VALUES(1)")).join();
            assertEquals(next.view(), db.read(s -> store.load(s, id)).view());
            Integer tiers = db.read(s -> s.queryOne("SELECT COUNT(*) FROM upgrades", SqlSession.ParamBinder.NONE, r -> r.getInt(1)));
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
            assertEquals(18, t.all().size());
            var store = new IslandStore(t, PROFILE);
            var flags = new IslandPermissions();
            db.writeTransactionVoid(s -> {
                store.init(s);
                flags.persist(t, s);
            });
            UUID owner = UUID.randomUUID();
            List<String> worlds = List.of("sky_islands", "sky_nether");
            UUID a = db.writeTransaction(s -> store.reserve(s, owner, "A", "classic", flags, worlds));
            assertThrows(UncheckedSqlException.class, () -> db.writeTransaction(s -> store.reserve(s, owner, "B", "classic", flags, worlds)));
            var creating = db.read(s -> store.load(s, a));
            var active = transition(store, creating, IslandStatus.ACTIVE);
            assertThrows(IllegalStateException.class, () -> transition(store, creating, IslandStatus.ACTIVE));
            var removed = transition(store, active, IslandStatus.SOFT_DELETED);
            UUID b = db.writeTransaction(s -> store.reserve(s, owner, "B", "classic", flags, worlds));
            assertThrows(UncheckedSqlException.class, () -> transition(store, removed, IslandStatus.ACTIVE));
            var retiring = transition(store, db.read(s -> store.load(s, b)), IslandStatus.DELETING);
            db.writeTransactionVoid(s -> store.recycle(s, retiring, owner, true));
            Integer purgeAudits = db.read(s -> s.queryOne(
                    "SELECT COUNT(*) FROM " + t.audit + " WHERE island_id=? AND action='PURGE' AND actor_uuid=?",
                    p -> p.setString(1, b.toString()).setString(2, owner.toString()), r -> r.getInt(1)));
            assertEquals(1, purgeAudits);
            for (String table : List.of(t.roles, t.members, t.coops, t.meta, t.bans, t.worldAccess, t.worldRoles, t.worldMembers)) {
                Integer count = db.read(s -> s.queryOne("SELECT COUNT(*) FROM " + table + " WHERE island_id=?",
                        p -> p.setString(1, b.toString()), r -> r.getInt(1)));
                assertEquals(0, count);
            }
            var restored = transition(store, removed, IslandStatus.ACTIVE);
            assertTrue(restored.members.containsKey(owner));
            // Recycled slot must remain unavailable (cleaned=0) until physical drain confirms it clean.
            UUID uncleanedCheck = db.writeTransaction(s -> store.reserve(s, UUID.randomUUID(), "U", "classic", flags, worlds));
            assertNotEquals(retiring.slot, db.read(s -> store.load(s, uncleanedCheck)).slot);
            db.writeTransactionVoid(s -> s.update("UPDATE " + t.recycled + " SET cleaned=1 WHERE game_mode=? AND spiral_index=?",
                    p -> p.setString(1, PROFILE.id()).setLong(2, retiring.slot)));
            UUID c = db.writeTransaction(s -> store.reserve(s, UUID.randomUUID(), "C", "classic", flags, worlds));
            assertEquals(retiring.slot, db.read(s -> store.load(s, c)).slot);
            var blocked = UUID.randomUUID();
            db.writeTransactionVoid(s -> s.update("INSERT INTO " + t.bans + "(island_id,player_uuid) VALUES(?,?)",
                    p -> p.setString(1, a.toString()).setString(2, blocked.toString())));
            var directory = new IslandGridDirectory(store.grid);
            db.read(s -> {
                store.index(s, directory);
                return null;
            });
            directory.publish();
            assertTrue(directory.members(a).contains(owner));
            assertThrows(UnsupportedOperationException.class, () -> directory.members(a).clear());
            assertTrue(directory.banned(a, blocked));
            assertFalse(directory.banned(a, owner));
            assertNull(directory.entry(a).hot);
            assertTrue(directory.locked(a, "sky_islands", false));
            assertNull(directory.entry(a).hot);
            var members = restored.members.keySet();
            directory.update(restored, members);
            assertFalse(directory.banned(a, blocked));
            assertEquals(restored.view(), directory.member(owner));
            assertNull(directory.at(retiring.area.anchorX(), retiring.area.anchorZ()));
            assertEquals(restored.view(), directory.at(restored.area.minX(), restored.area.maxZ()));
            assertNull(directory.at(restored.area.minX() - 1, restored.area.maxZ()));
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
            var flags = new IslandPermissions();
            var error = assertThrows(UncheckedSqlException.class, () -> db.writeTransactionVoid(s -> flags.persist(tables, s)));
            assertTrue(error.getCause().getMessage().contains("parent_key"));
            assertEquals(List.of(42), db.read(s -> s.queryList("SELECT id FROM " + tables.permissions,
                    SqlSession.ParamBinder.NONE, row -> row.getInt(1))));
        }
    }

    @Test
    void storesWorldRoleTemplateLinkInCleanV1Schema() {
        try (var io = new BackgroundIoExecutor("sky-role", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("roles.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var store = new IslandStore(t, PROFILE);
            var flags = new IslandPermissions();
            UUID id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(t, s);
                return store.reserve(s, UUID.randomUUID(), "A", "classic", flags, List.of("sky_islands", "sky_nether"));
            });
            var bits = TriStateBitSet.EMPTY.with(flags.id("container"), TriStateBitSet.Value.ALLOW);
            var key = id + "/base";
            db.writeTransactionVoid(s -> s.update("INSERT INTO " + t.templates + " VALUES(?,'ROLE',?,?)",
                    p -> p.setString(1, key).setString(2, id.toString()).setBytes(3, bits.encode())));
            flags.templateChanged(key, bits);
            for (String action : List.of("link member base", "unlink member")) {
                var before = db.read(s -> store.load(s, id));
                var next = before.copy();
                var op = TemplateChange.parse(before, "sky_islands", action.split(" "));
                op.apply(flags, next, op.contents(flags, before));
                db.writeTransactionVoid(s -> store.update(s, before, next));
                var reloaded = db.read(s -> store.load(s, id));
                var worldRole = reloaded.world("sky_islands").roles.get("member");
                assertEquals(op.action().equals("link") ? key : null, worldRole.template());
                assertArrayEquals(bits.encode(), flags.materializeWorldRole(worldRole.bits(), worldRole.template()).encode());
                assertNull(reloaded.world("sky_nether").roles.get("member").template());
                String stored = db.read(s -> s.queryOne(
                        "SELECT template_id FROM " + t.worldRoles + " WHERE world_key='sky_islands' AND role_id='member'",
                        SqlSession.ParamBinder.NONE, row -> row.nullableString(1)));
                assertEquals(worldRole.template(), stored);
            }
        }
    }

    @Test
    void presetsAndIndividualOverrides() {
        try (var io = new BackgroundIoExecutor("sky-perms", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("flags.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var store = new IslandStore(t, PROFILE);
            var flags = new IslandPermissions();
            UUID id = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(t, s);
                return store.reserve(s, UUID.randomUUID(), "A", "classic", flags, List.of("sky_islands"));
            });
            var data = db.read(s -> store.load(s, id));
            var guest = UUID.randomUUID();
            assertFalse(data.mayEnter("sky_islands", guest, flags));
            flags.preset(data, "sky_islands", "market");
            assertTrue(data.mayEnter("sky_islands", guest, flags));
            assertTrue(flags.allowed(data, "sky_islands", guest, "trade"));
            assertFalse(flags.allowed(data, "sky_islands", guest, "container"));
            assertFalse(flags.allowed(data, "sky_islands", guest, "egg"));
            flags.preset(data, "sky_islands", "PRIVATE");
            assertFalse(data.mayEnter("sky_islands", guest, flags));
            assertEquals("private", data.world("sky_islands").preset);
            data.members.put(guest, new IslandData.Member("member", TriStateBitSet.EMPTY));
            assertFalse(flags.allowed(data, "sky_islands", guest, "spawner"));
            assertTrue(flags.allowed(data, "sky_islands", guest, "break"));
            data.world("sky_islands").members.put(guest, TriStateBitSet.EMPTY.with(flags.id("spawner"), TriStateBitSet.Value.ALLOW));
            assertTrue(flags.allowed(data, "sky_islands", guest, "spawner"));
            assertFalse(flags.allowedIsland(data, guest, "upgrade"));
            assertEquals("lock", PermissionScope.of(flags, data, "sky_islands", "visitor").explain("break").conflict());
            var denied = TriStateBitSet.EMPTY.with(flags.id("spawner"), TriStateBitSet.Value.ALLOW).with(flags.id("build"), TriStateBitSet.Value.DENY);
            data.roles.put("builder", new IslandData.Role(101, TriStateBitSet.EMPTY));
            data.world("sky_islands").roles.put("builder", new IslandData.WorldRole(denied, null));
            data.members.put(guest, new IslandData.Member("builder", TriStateBitSet.EMPTY));
            data.world("sky_islands").members.remove(guest);
            assertEquals("build", PermissionScope.of(flags, data, "sky_islands", "builder").explain("spawner").conflict());
            assertEquals("build", PermissionScope.of(flags, data, "sky_islands", guest.toString()).explain("spawner").conflict());
            assertFalse(flags.allowed(data, "sky_islands", guest, "spawner"));
            data.world("sky_islands").members.put(guest, TriStateBitSet.EMPTY.with(flags.id("build"), TriStateBitSet.Value.ALLOW));
            assertEquals("", PermissionScope.of(flags, data, "sky_islands", guest.toString()).explain("spawner").conflict());
            assertTrue(flags.allowed(data, "sky_islands", guest, "spawner"));
        }
    }

    @Test
    void oldLoadAndEvictionCannotOverwriteNewIslandRevision() {
        var directory = new IslandGridDirectory(new SpiralGrid(32, 15));
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo",
                new Island.Area(0, 0, 32, 3, 15, 80), "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 0, "sky", 0);
        directory.index(island);
        directory.publish();
        directory.attach(island, data);
        var before = directory.atEntry(0, 0);
        var next = data.copy();
        next.version++;
        next.area = data.area.resize(5);
        var members = next.members.keySet();
        directory.update(next, members);
        directory.evict(island.id(), data);
        assertThrows(com.aether.sky.api.SkyProblem.class, () -> directory.attach(island, data));
        assertSame(data, before.hot);
        assertSame(next, directory.atEntry(42, 0).hot);
        directory.evict(island.id(), next);
        assertNull(directory.atEntry(0, 0).hot);
        directory.attach(next.view(), next.copy());
        directory.evict(island.id(), next);
        assertNotNull(directory.entry(island.id()).hot);
    }

    @Test
    void gridDirectoryEntryFreezePow2AndNonPow2Work() {
        for (int spacing : List.of(32, 30)) {
            SpiralGrid grid = new SpiralGrid(spacing, 15);
            IslandGridDirectory dir = new IslandGridDirectory(grid);
            UUID id = UUID.randomUUID();
            UUID owner = UUID.randomUUID();
            Island island = new Island(id, owner, "demo",
                    new Island.Area(1, -1, spacing, 3, 15, 80), "classic", 1);
            dir.index(island);
            IslandGridDirectory.Entry entry = dir.entry(id);
            dir.publish();
            assertSame(entry, dir.atEntry(island.area().anchorX(), island.area().anchorZ()));
            assertSame(entry, dir.entry(id));
            assertFalse(dir.entry(id).frozen());
            dir.setFrozen(id, true);
            assertTrue(dir.atEntry(island.area().anchorX(), island.area().anchorZ()).frozen());
            dir.setFrozen(id, false);
            assertFalse(dir.entry(id).frozen());
            dir.track(owner, id);
            assertEquals(id, dir.position(owner));
            dir.track(owner, id);
            assertEquals(List.of(owner), dir.onlinePlayersOnIsland(id));
            dir.track(owner, null);
            assertNull(dir.position(owner));

            dir.track(owner, id);
            IslandData data = new IslandData(island, IslandStatus.ACTIVE, 0, "sky", 0);
            data.members.put(owner, new IslandData.Member("owner", TriStateBitSet.EMPTY));
            dir.attach(island, data);
            var pending = data.copy();
            pending.transition(IslandStatus.MUTATING);
            dir.update(pending, data.members.keySet());
            dir.setFrozen(id, false);
            assertFalse(dir.active(id));
            assertTrue(dir.all().isEmpty());
            entry = dir.atEntry(island.area().anchorX(), island.area().anchorZ());
            assertTrue(entry.frozen());
            assertNull(entry.hot);
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> dir.attach(pending.view(), data));
            assertEquals(island, dir.member(owner));
            assertEquals(java.util.Set.of(owner), dir.members(id));
            assertNull(dir.position(owner));
            dir.track(owner, id);
            assertNull(dir.position(owner));

            var restored = pending.copy();
            restored.transition(IslandStatus.ACTIVE);
            dir.update(restored, pending.members.keySet());
            assertEquals(1, dir.all().size());
            assertTrue(dir.entry(id).frozen());
            dir.setFrozen(id, false);
            assertTrue(dir.active(id));
            var removed = restored.copy();
            removed.transition(IslandStatus.SOFT_DELETED);
            dir.update(removed, restored.members.keySet());
            assertNull(dir.entry(id));
            assertNull(dir.member(owner));
            assertTrue(dir.members(id).isEmpty());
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
            var flags = new IslandPermissions();
            db.writeTransactionVoid(s -> {
                store.init(s);
                flags.persist(t, s);
            });
            UUID owner = UUID.randomUUID();
            UUID id = db.writeTransaction(s -> store.reserve(s, owner, "Q", "classic", flags, List.of("sky_islands")));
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
}

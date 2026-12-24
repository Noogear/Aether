package com.aether.sky.app;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.permission.PermissionDraft;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.Value.*;
import static org.junit.jupiter.api.Assertions.*;

final class PermissionWorkflowTest {
    @TempDir Path folder;
    private final IslandPermissions flags = new IslandPermissions();
    private final UUID actor = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final IslandData data = new IslandData(new Island(UUID.randomUUID(), owner, "demo",
            new Island.Area(0, 0, 32, 3, 31, 80), "classic", true, 7), IslandStatus.ACTIVE, 0, "test", 0);

    @BeforeEach
    void seedFlags() {
        flags.registerMember("sky_bank:funds", "", false);
        flags.registerMember("sky_bank:deposit", "sky_bank:funds", true);
        flags.registerMember("sky_bank:withdraw", "sky_bank:funds", false);
        flags.registerMember("sky_bank:spend", "sky_bank:funds", false);
        try (var io = new BackgroundIoExecutor("flag-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            db.writeTransactionVoid(s -> flags.persist(t, s));
        }
        flags.initialize(data);
        data.members.put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
    }

    @Test
    void repeatedClicksAreLocalUntilAppliedAndCannotReplayStaleState() {
        var draft = new PermissionDraft();
        var scope = PermissionScope.of(flags, data, "member");
        int id = flags.id("beacon");
        for (var expected : List.of(INHERIT, ALLOW, DENY)) {
            draft.cycle(scope.local(), id, data.version);
            assertEquals(expected, draft.preview(scope.local()).value(id));
            assertFalse(flags.allowed(data, actor, "beacon"));
        }
        assertEquals(0, draft.size());
        draft.cycle(scope.local(), id, 7);
        draft.cycle(scope.local(), flags.id("hopper"), 7);
        assertTrue(draft.stale(8));
        assertThrows(IllegalStateException.class, () -> draft.cycle(scope.local(), id, 8));
        scope.with(draft.preview(scope.local())).store(data);
        assertTrue(flags.allowed(data, actor, "beacon"));
        assertTrue(flags.allowed(data, actor, "hopper"));
        assertFalse(flags.allowed(data, actor, "spawner"));
    }

    @Test
    void financialRightsStayIndependentOfManagementAndTravel() {
        data.members.put(actor, new IslandData.Member("member", flags.allow("manage", "travel")));
        assertTrue(flags.allowed(data, actor, "sky_bank:deposit"));
        assertFalse(flags.allowed(data, actor, "sky_bank:withdraw"));
        assertFalse(flags.allowed(data, actor, "sky_bank:spend"));
        assertFalse(flags.editable("visitor", "sky_bank:funds"));
        assertFalse(PermissionScope.of(flags, data, "coop").explain("sky_bank:deposit").allowed());
        UUID collaborator = UUID.randomUUID();
        data.coops.put(collaborator, new IslandData.Coop(Long.MAX_VALUE, false, "member"));
        assertFalse(flags.allowed(data, collaborator, "sky_bank:deposit"));
        assertFalse(flags.allowed(data, owner, "pvp"));
        assertTrue(flags.allowed(data, owner, "visitor_safe"));
        assertThrows(SkyProblem.class, () -> PermissionActions.validate(data, actor, 7));
        assertThrows(SkyProblem.class, () -> PermissionActions.validate(data, owner, 6));
    }

    @Test
    void restartKeepsIdsAndRejectsReparentingExistingPermissions() {
        try (var io = new BackgroundIoExecutor("flag-restart", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var tables = new SkySchema(db);
            tables.migrate();
            var reloaded = new IslandPermissions();
            reloaded.registerMember("sky_bank:funds", "", false);
            reloaded.registerMember("sky_bank:spend", "sky_bank:funds", false);
            db.writeTransactionVoid(s -> reloaded.persist(tables, s));
            assertEquals(flags.id("sky_bank:spend"), reloaded.id("sky_bank:spend"));
            var changed = new IslandPermissions();
            changed.registerMember("sky_bank:spend", "manage", false);
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> changed.persist(tables, s)));
        }
    }

    @Test
    void descriptionsAgreeWithAuthorizationAcrossScopesAndOverrides() {
        String id = data.id + "/construction";
        flags.templateChanged(id, flags.allow("build", "container").with(flags.id("team"), DENY));
        data.roles.put("member", new IslandData.Role(100, flags.allow("invite"), id));
        data.members.put(actor, new IslandData.Member("member", flags.allow("spawner")));
        var member = PermissionScope.of(flags, data, actor.toString());
        assertEquals("personal", member.explain("spawner").source());
        assertEquals("team", member.explain("invite").conflict());
        assertEquals("template", member.explain("place").source());
        assertEquals("build", member.explain("place").parent());
        for (String key : flags.keys()) {
            if (flags.editable("member", key)) assertEquals(flags.allowed(data, actor, key), member.explain(key).allowed(), key);
        }
        for (String preset : List.of("friends", "private", "tour", "market")) {
            flags.preset(data, preset);
            var visitor = PermissionScope.of(flags, data, "visitor");
            for (String key : flags.keys()) {
                if (flags.editable("visitor", key)) assertEquals(flags.allowed(data, UUID.randomUUID(), key), visitor.explain(key).allowed(), key);
            }
        }
    }

    @Test
    void linkCopyDetachAndDeletePreserveIntendedRoleBits() {
        String id = data.id + "/base";
        flags.templateChanged(id, flags.allow("build"));
        for (String role : List.of("member", "manager", "coop")) {
            var op = TemplateChange.parse(data, new String[]{"link", role, "base"});
            op.apply(flags, data, op.contents(flags, data));
        }
        var copy = TemplateChange.parse(data, new String[]{"copy", "manager", "base"});
        copy.apply(flags, data, copy.contents(flags, data));
        flags.templateChanged(id, flags.allow("interact"));
        assertNull(data.roles.get("manager").template());
        assertEquals(ALLOW, flags.materialize(data.roles.get("manager")).value(flags.id("build")));
        assertFalse(flags.allowed(data, actor, "break"));
        var unlink = TemplateChange.parse(data, new String[]{"unlink", "coop"});
        unlink.apply(flags, data, unlink.contents(flags, data));
        assertNull(data.roles.get("coop").template());
        var before = PermissionScope.of(flags, data, "member");
        before.with(before.local().with(flags.id("door"), DENY)).store(data);
        var delete = TemplateChange.parse(data, new String[]{"delete", "base"});
        assertEquals(List.of("member"), delete.linked(data));
        delete.apply(flags, data, delete.contents(flags, data));
        flags.templateChanged(id, null);
        assertFalse(flags.allowed(data, actor, "door"));
        assertTrue(flags.allowed(data, actor, "container"));
        assertNull(data.roles.get("member").template());
        assertTrue(flags.templates(data.id).isEmpty());
    }

    @Test
    void templateCommandsRejectUnexpectedArguments() {
        for (String input : List.of("delete member base", "delete", "unlink member base", "save member",
                "link member base extra", "copy member", "remove member base")) {
            assertThrows(SkyProblem.class, () -> TemplateChange.parse(data, input.split(" ")), input);
        }
    }

    @Test
    void namesAndTemplatesCannotEscapeIslandScope() {
        assertEquals("a-b_2", PermissionActions.name("a-b_2"));
        assertEquals("a".repeat(24), PermissionActions.name("a".repeat(24)));
        for (String invalid : List.of("", "a".repeat(25), "../escape", "a b", "a|b")) {
            assertThrows(SkyProblem.class, () -> PermissionActions.name(invalid));
        }
        flags.templateChanged(UUID.randomUUID() + "/base", flags.allow("build"));
        assertTrue(flags.templates(data.id).isEmpty());
        var link = TemplateChange.parse(data, new String[]{"link", "member", "base"});
        assertThrows(SkyProblem.class, () -> link.contents(flags, data));
    }
}

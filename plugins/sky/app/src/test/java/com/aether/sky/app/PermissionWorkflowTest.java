package com.aether.sky.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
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
    private static final String MAIN_WORLD = "sky_islands";
    private static final String NETHER_WORLD = "sky_nether";

    @TempDir Path folder;
    private final IslandPermissions flags = new IslandPermissions();
    private final UUID actor = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final IslandData data = new IslandData(new Island(UUID.randomUUID(), owner, "demo",
            new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7), IslandStatus.ACTIVE, 0, "test", 0);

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
        flags.initialize(data, List.of(MAIN_WORLD, NETHER_WORLD));
        data.members.put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
    }

    @Test
    void warmupCannotTurnAMemberTripIntoAVisitOrChangeTheVisitorDestination() {
        assertTrue(data.canUseHome("nether", NETHER_WORLD, actor, true, false, flags));
        data.members.remove(actor);
        assertFalse(data.canUseHome("nether", NETHER_WORLD, actor, true, false, flags));
        assertFalse(data.canUseHome("main", MAIN_WORLD, actor, true, true, flags));
        assertTrue(data.canUseHome("main", MAIN_WORLD, actor, false, false, flags));
        data.meta.put("primary", "nether");
        assertFalse(data.canUseHome("main", MAIN_WORLD, actor, false, false, flags));
    }

    @Test
    void staleDraftAndSharedTemplateCannotChangeLockedWorld() {
        var draft = new PermissionEditor.Draft(flags);
        var scope = PermissionScope.of(flags, data, NETHER_WORLD, actor.toString());
        draft.cycle(data.version, scope.localFor(FlagDomain.WORLD), flags.id("fly"));
        var after = draft.applyTo(flags, data.version, scope);
        assertThrows(SkyProblem.class, () -> draft.applyTo(flags, data.version + 1, scope));
        String base = data.id + "/base";
        flags.templateChanged(base, TriStateBitSet.EMPTY.with(flags.id("spawner"), ALLOW));
        var cfg = PermissionPolicyConfig.parse(YamlLoader.parseString("""
                worlds:
                  sky_nether:
                    exposure:
                      fly: {mode: HIDDEN}
                      spawner: {mode: READONLY}
                    defaults: {pvp: ALLOW}
                """), new ConfigDiagnostics());
        try (var io = new BackgroundIoExecutor("reload", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            flags.commitState(db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(cfg, ProtectionRuleConfig.standard()), t, s)));
        }
        assertThrows(SkyProblem.class, () -> draft.applyTo(flags, data.version, scope));
        assertThrows(SkyProblem.class, () -> after.store(data));
        for (String action : List.of("copy", "link")) {
            var op = TemplateChange.parse(data, NETHER_WORLD, new String[]{action, "member", "base"});
            assertThrows(SkyProblem.class, () -> op.apply(flags, data, op.contents(flags, data)));
        }
        assertFalse(flags.allowed(data, NETHER_WORLD, actor, "spawner"));
        data.world(NETHER_WORLD).roles.put("member", new IslandData.WorldRole(TriStateBitSet.EMPTY, base));
        var save = TemplateChange.parse(data, MAIN_WORLD, new String[]{"save", "member", "base"});
        assertThrows(SkyProblem.class, () -> save.apply(flags, data, save.contents(flags, data)));
        var toggle = new TemplateChange("toggle", "spawner", base, data.id, MAIN_WORLD, data.version);
        assertThrows(SkyProblem.class, () -> toggle.apply(flags, data, toggle.contents(flags, data)));
        var rules = PermissionScope.of(flags, data, NETHER_WORLD, "rule");
        assertTrue(rules.explain("pvp").allowed());
        assertEquals("server-default", rules.explain("pvp").source());
        var denied = rules.withFlag("pvp", DENY);
        assertEquals("rule", denied.explain("pvp").source());
        assertFalse(denied.explain("pvp").allowed());
        denied.store(data);
        assertFalse(flags.policy(NETHER_WORLD).rule(data, NETHER_WORLD, ActionTargetClassifier.Key.PVP));
        rules.withFlag("pvp", INHERIT).store(data);
        assertTrue(flags.policy(NETHER_WORLD).rule(data, NETHER_WORLD, ActionTargetClassifier.Key.PVP));
    }

    @Test
    void repeatedClicksAreLocalUntilAppliedAndRouteDomainsCorrectly() {
        var draft = new PermissionEditor.Draft(flags);
        var scope = PermissionScope.of(flags, data, MAIN_WORLD, "member");
        int beacon = flags.id("beacon");
        for (var expected : List.of(INHERIT, ALLOW, DENY)) {
            draft.cycle(data.version, scope.localFor(FlagDomain.WORLD), beacon);
            assertEquals(expected, draft.applyTo(flags, data.version, scope).localFor(FlagDomain.WORLD).value(beacon));
            assertFalse(flags.allowed(data, MAIN_WORLD, actor, "beacon"));
        }
        assertEquals(0, draft.size());
        draft.cycle(data.version, scope.localFor(FlagDomain.WORLD), beacon);
        draft.cycle(data.version, scope.localFor(FlagDomain.WORLD), flags.id("hopper"));
        draft.cycle(data.version, scope.localFor(FlagDomain.ISLAND), flags.id("invite"));
        draft.applyTo(flags, data.version, scope).store(data);
        assertTrue(flags.allowed(data, MAIN_WORLD, actor, "beacon"));
        assertTrue(flags.allowed(data, MAIN_WORLD, actor, "hopper"));
        assertFalse(flags.allowed(data, MAIN_WORLD, actor, "spawner"));
        assertFalse(flags.allowed(data, NETHER_WORLD, actor, "beacon"));
        assertTrue(flags.allowedIsland(data, actor, "invite"));

        var ruleScope = PermissionScope.of(flags, data, MAIN_WORLD, "rule");
        var ruleDraft = new PermissionEditor.Draft(flags);
        int pvp = flags.id("pvp");
        ruleDraft.cycle(data.version, ruleScope.localFor(FlagDomain.WORLD), pvp);
        assertEquals(ALLOW, ruleDraft.applyTo(flags, data.version, ruleScope).localFor(FlagDomain.WORLD).value(pvp));
        ruleDraft.cycle(data.version, ruleScope.localFor(FlagDomain.WORLD), pvp);
        assertEquals(DENY, ruleDraft.applyTo(flags, data.version, ruleScope).localFor(FlagDomain.WORLD).value(pvp));
        ruleDraft.cycle(data.version, ruleScope.localFor(FlagDomain.WORLD), pvp);
        assertEquals(INHERIT, ruleDraft.applyTo(flags, data.version, ruleScope).localFor(FlagDomain.WORLD).value(pvp));
        assertEquals(0, ruleDraft.size());
    }

    @Test
    void worldScopedFlagsFailFastWithoutWorldKey() {
        assertThrows(IllegalArgumentException.class, () -> flags.allowed(data, null, actor, "break"));
        assertThrows(IllegalArgumentException.class, () -> flags.allowedIsland(data, actor, "sethome"));
        assertThrows(IllegalArgumentException.class, () -> flags.allowed(data, "", owner, "fly"));
        assertTrue(flags.allowedIsland(data, owner, "invite"));
    }

    @Test
    void financialRightsStayIndependentOfManagementAndTravel() {
        data.members.put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY.with(flags.id("manage"), ALLOW)));
        data.world(MAIN_WORLD).members.put(actor, TriStateBitSet.EMPTY.with(flags.id("travel"), ALLOW));
        assertTrue(flags.allowedIsland(data, actor, "sky_bank:deposit"));
        assertFalse(flags.allowedIsland(data, actor, "sky_bank:withdraw"));
        assertFalse(flags.allowedIsland(data, actor, "sky_bank:spend"));
        assertFalse(flags.editable(MAIN_WORLD, TargetScope.VISITOR, "sky_bank:funds"));
        assertFalse(PermissionScope.of(flags, data, MAIN_WORLD, "coop").explain("sky_bank:deposit").allowed());
        UUID collaborator = UUID.randomUUID();
        data.coops.put(collaborator, new IslandData.Coop(Long.MAX_VALUE, false, "member"));
        assertFalse(flags.allowedIsland(data, collaborator, "sky_bank:deposit"));
        assertTrue(flags.allowed(data, MAIN_WORLD, collaborator, "place"));
        for (var player : List.of(collaborator, actor, owner, UUID.randomUUID())) {
            boolean both = flags.allowed(data, MAIN_WORLD, player, "place")
                    && flags.allowed(data, MAIN_WORLD, player, "sky_bank:deposit");
            assertEquals(both, flags.policy(MAIN_WORLD).denied(data, data.world(MAIN_WORLD), player, flags.requireFlag("place"), flags.requireFlag("sky_bank:deposit")) == null);
            assertEquals(both, flags.policy(MAIN_WORLD).denied(data, data.world(MAIN_WORLD), player, flags.requireFlag("sky_bank:deposit"), flags.requireFlag("place")) == null);
        }
        assertFalse(flags.allowed(data, MAIN_WORLD, owner, "pvp"));
        assertTrue(flags.allowed(data, MAIN_WORLD, owner, "visitor_safe"));
        assertThrows(SkyProblem.class, () -> PermissionActions.validate(data, actor, 7));
        assertThrows(SkyProblem.class, () -> PermissionActions.validate(data, owner, 6));
    }

    @Test
    void reloadBindsRulesAndPermissionsTogetherAndKeepsTheFirstFailure() {
        var previous = flags.policy(MAIN_WORLD);
        var access = data.world(MAIN_WORLD);
        var cfg = PermissionPolicyConfig.parse(YamlLoader.parseString("""
                global:
                  forced: {environment: DENY, manage: DENY, spawner: DENY}
                worlds:
                  sky_islands:
                    forced: {fluid: ALLOW, sethome: ALLOW}
                """), new ConfigDiagnostics());
        try (var io = new BackgroundIoExecutor("reload", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            var files = new IslandPermissions.PolicyFiles(cfg, ProtectionRuleConfig.standard());
            flags.commitState(db.read(s -> flags.preparePolicy(files, t, s)));
        }
        var policy = flags.policy(MAIN_WORLD);
        assertTrue(previous.rule(data, MAIN_WORLD, ActionTargetClassifier.Key.FLUID));
        assertFalse(policy.rule(data, MAIN_WORLD, ActionTargetClassifier.Key.FLUID));
        assertFalse(flags.allowed(data, MAIN_WORLD, owner, "fluid"));
        assertFalse(flags.allowed(data, MAIN_WORLD, owner, "sethome"));
        var explained = PermissionScope.of(flags, data, MAIN_WORLD, "rule").explain("fluid");
        assertFalse(explained.allowed());
        assertEquals("environment", explained.parent());
        assertFalse(flags.editable(MAIN_WORLD, TargetScope.RULE, "fire"));
        var first = flags.requireFlag("place");
        var second = flags.requireFlag("spawner");
        access.members.put(actor, TriStateBitSet.EMPTY.with(first.id(), DENY));
        assertSame(first, policy.denied(data, access, actor, first, second));
        assertSame(second, policy.denied(data, access, owner, first, second));
        access.members.put(actor, TriStateBitSet.EMPTY.with(first.id(), ALLOW));
        assertSame(second, policy.denied(data, access, actor, first, second));
        access.members.put(actor, TriStateBitSet.EMPTY.with(first.id(), ALLOW).with(first.parent(), DENY));
        assertSame(first, policy.denied(data, access, actor, first, second));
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
        flags.templateChanged(id, TriStateBitSet.EMPTY.with(flags.id("build"), ALLOW).with(flags.id("container"), ALLOW));
        data.roles.put("member", new IslandData.Role(100, TriStateBitSet.EMPTY.with(flags.id("invite"), ALLOW).with(flags.id("team"), DENY)));
        data.world(MAIN_WORLD).roles.put("member", new IslandData.WorldRole(TriStateBitSet.EMPTY, id));
        data.world(MAIN_WORLD).members.put(actor, TriStateBitSet.EMPTY.with(flags.id("spawner"), ALLOW));
        var member = PermissionScope.of(flags, data, MAIN_WORLD, actor.toString());
        assertEquals("personal", member.explain("spawner").source());
        assertEquals("team", member.explain("invite").conflict());
        assertEquals("template", member.explain("place").source());
        assertEquals("build", member.explain("place").parent());
        for (String key : flags.keys()) {
            if (flags.editable(MAIN_WORLD, TargetScope.MEMBER, key)) {
                assertEquals(flags.allowed(data, MAIN_WORLD, actor, key), member.explain(key).allowed(), key);
            }
        }
        for (String preset : List.of("friends", "private", "tour", "market")) {
            flags.preset(data, MAIN_WORLD, preset);
            var visitor = PermissionScope.of(flags, data, MAIN_WORLD, "visitor");
            for (String key : flags.keys()) {
                if (flags.editable(MAIN_WORLD, TargetScope.VISITOR, key)) {
                    assertEquals(flags.allowed(data, MAIN_WORLD, UUID.randomUUID(), key), visitor.explain(key).allowed(), key);
                }
            }
        }
    }

    @Test
    void linkCopyDetachAndDeleteOperateStrictlyOnWorldRolesAcrossAllWorlds() {
        String id = data.id + "/base";
        flags.templateChanged(id, TriStateBitSet.EMPTY.with(flags.id("build"), ALLOW));
        for (String role : List.of("member", "manager", "coop")) {
            var op = TemplateChange.parse(data, MAIN_WORLD, new String[]{"link", role, "base"});
            op.apply(flags, data, op.contents(flags, data));
        }
        // Also link 'member' in sky_nether to verify cross-world delete discovery
        var netherLink = TemplateChange.parse(data, NETHER_WORLD, new String[]{"link", "member", "base"});
        netherLink.apply(flags, data, netherLink.contents(flags, data));

        var copy = TemplateChange.parse(data, MAIN_WORLD, new String[]{"copy", "manager", "base"});
        copy.apply(flags, data, copy.contents(flags, data));
        flags.templateChanged(id, TriStateBitSet.EMPTY.with(flags.id("interact"), ALLOW));
        var mgrWorldRole = data.world(MAIN_WORLD).roles.get("manager");
        assertNull(mgrWorldRole.template());
        assertEquals(ALLOW, flags.materializeWorldRole(mgrWorldRole.bits(), mgrWorldRole.template()).value(flags.id("build")));
        assertFalse(flags.allowed(data, MAIN_WORLD, actor, "break"));

        var unlink = TemplateChange.parse(data, MAIN_WORLD, new String[]{"unlink", "coop"});
        unlink.apply(flags, data, unlink.contents(flags, data));
        assertNull(data.world(MAIN_WORLD).roles.get("coop").template());

        var before = PermissionScope.of(flags, data, MAIN_WORLD, "member");
        before.withFlag("door", DENY).store(data);
        var delete = TemplateChange.parse(data, MAIN_WORLD, new String[]{"delete", "base"});
        assertEquals(List.of(new TemplateChange.WorldLink(MAIN_WORLD, "member"),
                new TemplateChange.WorldLink(NETHER_WORLD, "member")), TemplateChange.linked(data, delete.id()));
        delete.apply(flags, data, delete.contents(flags, data));
        flags.templateChanged(id, null);
        assertFalse(flags.allowed(data, MAIN_WORLD, actor, "door"));
        assertTrue(flags.allowed(data, MAIN_WORLD, actor, "container"));
        assertTrue(flags.allowed(data, NETHER_WORLD, actor, "container"));
        assertNull(data.world(MAIN_WORLD).roles.get("member").template());
        assertNull(data.world(NETHER_WORLD).roles.get("member").template());
        assertTrue(flags.templates(data.id).isEmpty());
    }

    @Test
    void templateCommandsRejectUnexpectedArguments() {
        for (String input : List.of("delete member base", "delete", "unlink member base", "save member",
                "link member base extra", "copy member", "remove member base")) {
            assertThrows(SkyProblem.class, () -> TemplateChange.parse(data, MAIN_WORLD, input.split(" ")), input);
        }
    }

    @Test
    void namesAndTemplatesCannotEscapeIslandScope() {
        assertEquals("a-b_2", PermissionActions.name("a-b_2"));
        assertEquals("a".repeat(24), PermissionActions.name("a".repeat(24)));
        for (String invalid : List.of("", "a".repeat(25), "../escape", "a b", "a|b")) {
            assertThrows(SkyProblem.class, () -> PermissionActions.name(invalid));
        }
        flags.templateChanged(UUID.randomUUID() + "/base", TriStateBitSet.EMPTY.with(flags.id("build"), ALLOW));
        assertTrue(flags.templates(data.id).isEmpty());
        var link = TemplateChange.parse(data, MAIN_WORLD, new String[]{"link", "member", "base"});
        assertThrows(SkyProblem.class, () -> link.contents(flags, data));
    }

    @Test
    void cachedHotFlagsAndOwnerPrecedenceWork() {
        assertNotNull(flags.flag("fluid"));
        assertNotNull(flags.flag("pistons"));
        assertNotNull(flags.flag("visitor_keep"));
        assertTrue(flags.policy(MAIN_WORLD).rule(data, MAIN_WORLD, ActionTargetClassifier.Key.FLUID));
        assertTrue(flags.policy(MAIN_WORLD).rule(data, MAIN_WORLD, ActionTargetClassifier.Key.VISITOR_KEEP));
        data.bans.add(owner);
        assertTrue(flags.allowed(data, MAIN_WORLD, owner, "break"));
        data.bans.remove(owner);
    }

    @Test
    void templateFlagCycleValidatesWorldDomainExistenceAndEditability() {
        String id = data.id + "/builder";
        assertThrows(SkyProblem.class, () -> TemplateLibrary.cycleFlag(flags, MAIN_WORLD, id, "break"));
        flags.templateChanged(id, TriStateBitSet.EMPTY);
        assertThrows(SkyProblem.class, () -> TemplateLibrary.cycleFlag(flags, MAIN_WORLD, id, "pvp"));
        // ISLAND-domain flags must not be stored in WORLD role templates
        assertThrows(SkyProblem.class, () -> TemplateLibrary.cycleFlag(flags, MAIN_WORLD, id, "invite"));
        int breakId = flags.id("break");
        for (var expected : List.of(ALLOW, DENY, INHERIT)) {
            TriStateBitSet next = TemplateLibrary.cycleFlag(flags, MAIN_WORLD, id, "break");
            assertEquals(expected, next.value(breakId));
            flags.templateChanged(id, next);
        }
    }

    @Test
    void dialogsAndPanelsCompileCleanlyAcrossLocales() {
        Path resources = Path.of("src/main/resources");
        for (String locale : List.of("zh_cn", "en_us")) {
            var labels = YamlLoader.loadFile(resources.resolve("lang/" + locale + "/views.yml"));
            var opts = new YamlLoadOptions(ConfigInterpolator.of(k -> labels.string(k, null)), true);
            for (String view : List.of("coop", "role-edit", "profile", "addhome", "homeedit", "template-name")) {
                var diag = new ConfigDiagnostics();
                var parsed = YamlLoader.loadFile(view, resources.resolve("views/dialogs/" + view + ".yml"), opts, diag);
                diag.throwIfErrors(locale + ":" + view);
                var compiled = assertInstanceOf(DialogTemplate.class, ViewTemplates.parse(parsed));
                if ("coop".equals(view)) assertTrue(compiled.sourceIds().contains("sky:coop_roles"));
            }
            for (String panel : List.of("perms", "advanced", "permission-editor", "team", "hub")) {
                var diag = new ConfigDiagnostics();
                var parsed = YamlLoader.loadFile(panel, resources.resolve("views/panels/" + panel + ".yml"), opts, diag);
                diag.throwIfErrors(locale + ":" + panel);
                var compiled = assertInstanceOf(ContainerTemplate.class, ViewTemplates.parse(parsed));
                if ("hub".equals(panel)) {
                    var profile = compiled.slotRule('P');
                    assertEquals("sky:profile", profile.sourceId());
                    assertEquals(2, profile.branches().size());
                    assertTrue(profile.branches().stream().noneMatch(icon -> icon.actions().isEmpty()));
                }
                if ("perms".equals(panel)) assertTrue(compiled.sourceIds().contains("sky:presets"));
            }
        }
    }
}

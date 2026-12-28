package com.aether.sky.app.ui;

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
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.ActionTargetClassifier;
import com.aether.sky.app.permission.IslandAccessSnapshot;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.permission.PermissionFixture;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.Value.*;
import static org.junit.jupiter.api.Assertions.*;

final class PermissionWorkflowTest {
    private static final String MAIN_WORLD = "sky_islands";
    private static final String NETHER_WORLD = "sky_nether";

    @TempDir Path folder;
    private final IslandPermissions flags = PermissionFixture.create();
    private final UUID actor = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final IslandData data = new IslandData(new Island(UUID.randomUUID(), owner, "demo",
            new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7), IslandStatus.ACTIVE, 0, "test", 0);

    @BeforeEach
    void seedFlags() {
        flags.registerIsland("sky_bank:funds", "", true, false);
        flags.registerIsland("sky_bank:deposit", "sky_bank:funds", true, true);
        flags.registerIsland("sky_bank:withdraw", "sky_bank:funds", true, false);
        flags.registerIsland("sky_bank:spend", "sky_bank:funds", true, false);
        try (var io = new BackgroundIoExecutor("flag-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            db.writeTransactionVoid(s -> flags.persist(t, s));
        }
        flags.initialize(data, List.of(MAIN_WORLD, NETHER_WORLD));
        data.members().put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
    }

    @Test
    void grantsMustFitTheEditorsEffectiveRightsInTheDestination() {
        data.members().put(actor, new IslandData.Member("admin", TriStateBitSet.EMPTY));
        assertFalse(PermissionCommands.editable(data, actor, "manager", null));
        assertTrue(PermissionCommands.editable(data, actor, "builder", null));
        for (var key : List.of("spawner", "beacon", "hopper", "upgrade")) {
            var next = data.copy();
            PermissionScope.of(flags, data, MAIN_WORLD, "builder").withFlag(flags.requireFlag(key), ALLOW).store(next);
            assertThrows(SkyProblem.class, () -> flags.checkDelegation(data, next, actor), key);
            assertDoesNotThrow(() -> flags.checkDelegation(data, next, owner));
        }
        data.world(MAIN_WORLD).members().put(actor, TriStateBitSet.EMPTY.with(flags.id("hopper"), ALLOW));
        var local = data.copy();
        PermissionScope.of(flags, data, MAIN_WORLD, "builder").withFlag(flags.requireFlag("hopper"), ALLOW).store(local);
        assertDoesNotThrow(() -> flags.checkDelegation(data, local, actor));
        var remote = local.copy();
        PermissionScope.of(flags, local, NETHER_WORLD, "builder")
                .withLocal(local.requireTemplate("builder").world(MAIN_WORLD), local.requireTemplate("builder").bits()).store(remote);
        assertThrows(SkyProblem.class, () -> flags.checkDelegation(local, remote, actor));
        var reduced = data.copy();
        PermissionScope.of(flags, data, NETHER_WORLD, "builder").withFlag(flags.requireFlag("place"), DENY).store(reduced);
        assertDoesNotThrow(() -> flags.checkDelegation(data, reduced, actor));
    }

    @Test
    void parentChangesCannotUnmaskAnotherWorldOrPersonalOverrides() {
        data.members().put(actor, new IslandData.Member("manager", TriStateBitSet.EMPTY));
        data.world(NETHER_WORLD).members().put(actor, TriStateBitSet.EMPTY.with(flags.id("sethome"), DENY));
        var subject = UUID.randomUUID();
        data.members().put(subject, new IslandData.Member("builder", TriStateBitSet.EMPTY));
        data.world(NETHER_WORLD).members().put(subject, TriStateBitSet.EMPTY.with(flags.id("sethome"), ALLOW));
        var next = data.copy();
        PermissionScope.of(flags, data, MAIN_WORLD, "builder")
                .withFlag(flags.requireFlag("manage"), INHERIT).store(next);
        assertFalse(flags.allowed(data, NETHER_WORLD, subject, "sethome"));
        assertTrue(flags.allowed(next, NETHER_WORLD, subject, "sethome"));
        assertThrows(SkyProblem.class, () -> flags.checkDelegation(data, next, actor));
        data.world(NETHER_WORLD).members().remove(actor);
        next.world(NETHER_WORLD).members().remove(actor);
        assertDoesNotThrow(() -> flags.checkDelegation(data, next, actor));
        var inherit = data.copy();
        PermissionScope.of(flags, data, MAIN_WORLD, "builder")
                .withFlag(flags.requireFlag("spawner"), INHERIT).store(inherit);
        assertThrows(SkyProblem.class, () -> flags.checkDelegation(data, inherit, actor));
    }

    @Test
    void grantChecksCoverTemporaryAssignmentsAndLockedVisitorPresets() {
        data.members().put(actor, new IslandData.Member("manager", TriStateBitSet.EMPTY));
        var target = UUID.randomUUID();
        data.members().put(target, new IslandData.Member("member", TriStateBitSet.EMPTY));
        assertDoesNotThrow(() -> flags.checkAssignment(data, actor, null, "coop"));
        assertDoesNotThrow(() -> flags.checkAssignment(data, actor, target, "builder"));
        PermissionScope.of(flags, data, MAIN_WORLD, "builder")
                .withFlag(flags.requireFlag("spawner"), ALLOW).store(data);
        assertThrows(SkyProblem.class, () -> flags.checkAssignment(data, actor, target, "builder"));
        assertThrows(SkyProblem.class, () -> flags.checkAssignment(data, actor, null, "builder"));
        var next = data.copy();
        PermissionScope.of(flags, data, NETHER_WORLD, "visitor")
                .withFlag(flags.requireFlag("spawner"), ALLOW).store(next);
        assertThrows(SkyProblem.class, () -> flags.checkDelegation(data, next, actor));
        assertThrows(SkyProblem.class, () -> flags.setLocked(next, actor, NETHER_WORLD, false));
    }

    @Test
    void warmupCannotTurnAMemberTripIntoAVisitOrChangeTheVisitorDestination() {
        assertTrue(flags.canUseHome(data, "nether", NETHER_WORLD, actor, true, false));
        data.members().remove(actor);
        assertFalse(flags.canUseHome(data, "nether", NETHER_WORLD, actor, true, false));
        assertFalse(flags.canUseHome(data, "main", MAIN_WORLD, actor, true, true));
        assertTrue(flags.canUseHome(data, "main", MAIN_WORLD, actor, false, false));
        data.meta().put("primary", "nether");
        assertFalse(flags.canUseHome(data, "main", MAIN_WORLD, actor, false, false));
    }

    @Test
    void staleDraftAndEditedTemplateCannotChangeLockedWorld() {
        var draft = new PermissionEditor.Draft(flags);
        var scope = PermissionScope.of(flags, data, NETHER_WORLD, actor.toString());
        draft.cycle(data.version(), scope.localFor(FlagDomain.WORLD), flags.id("fly"));
        var after = draft.applyTo(flags, data.version(), scope);
        assertThrows(SkyProblem.class, () -> draft.applyTo(flags, data.version() + 1, scope));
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
            flags.stageStartupPolicy(new IslandPermissions.PolicyFiles(cfg, ProtectionRuleConfig.standard()));
            db.writeTransactionVoid(s -> flags.persist(t, s));
        }
        assertThrows(SkyProblem.class, () -> draft.applyTo(flags, data.version(), scope));
        assertThrows(SkyProblem.class, () -> after.store(data));
        var changed = PermissionScope.of(flags, data, NETHER_WORLD, "member")
                .withFlag(flags.requireFlag("spawner"), ALLOW);
        assertThrows(SkyProblem.class, () -> changed.store(data));
        assertFalse(flags.allowed(data, NETHER_WORLD, actor, "spawner"));
        var rules = PermissionScope.of(flags, data, NETHER_WORLD, "rule");
        assertTrue(rules.explain(flags.requireFlag("pvp")).allowed());
        assertEquals("server-default", rules.explain(flags.requireFlag("pvp")).source());
        var denied = rules.withFlag(flags.requireFlag("pvp"), DENY);
        assertEquals("rule", denied.explain(flags.requireFlag("pvp")).source());
        assertFalse(denied.explain(flags.requireFlag("pvp")).allowed());
        denied.store(data);
        assertFalse(flags.policy(NETHER_WORLD).rule(ActionTargetClassifier.Key.PVP).allows(data.world(NETHER_WORLD).rules()));
        rules.withFlag(flags.requireFlag("pvp"), INHERIT).store(data);
        assertTrue(flags.policy(NETHER_WORLD).rule(ActionTargetClassifier.Key.PVP).allows(data.world(NETHER_WORLD).rules()));
    }

    @Test
    void repeatedClicksAreLocalUntilAppliedAndRouteDomainsCorrectly() {
        var draft = new PermissionEditor.Draft(flags);
        var scope = PermissionScope.of(flags, data, MAIN_WORLD, "member");
        int beacon = flags.id("beacon");
        for (var expected : List.of(INHERIT, ALLOW, DENY)) {
            draft.cycle(data.version(), scope.localFor(FlagDomain.WORLD), beacon);
            assertEquals(expected, draft.applyTo(flags, data.version(), scope).localFor(FlagDomain.WORLD).value(beacon));
            assertFalse(flags.allowed(data, MAIN_WORLD, actor, "beacon"));
        }
        assertEquals(0, draft.size());
        draft.cycle(data.version(), scope.localFor(FlagDomain.WORLD), beacon);
        draft.cycle(data.version(), scope.localFor(FlagDomain.WORLD), flags.id("hopper"));
        draft.cycle(data.version(), scope.localFor(FlagDomain.ISLAND), flags.id("invite"));
        draft.applyTo(flags, data.version(), scope).store(data);
        assertTrue(flags.allowed(data, MAIN_WORLD, actor, "beacon"));
        assertTrue(flags.allowed(data, MAIN_WORLD, actor, "hopper"));
        assertFalse(flags.allowed(data, MAIN_WORLD, actor, "spawner"));
        assertFalse(flags.allowed(data, NETHER_WORLD, actor, "beacon"));
        assertTrue(flags.allowedIsland(data, actor, "invite"));

        var ruleScope = PermissionScope.of(flags, data, MAIN_WORLD, "rule");
        var ruleDraft = new PermissionEditor.Draft(flags);
        int pvp = flags.id("pvp");
        ruleDraft.cycle(data.version(), ruleScope.localFor(FlagDomain.WORLD), pvp);
        assertEquals(ALLOW, ruleDraft.applyTo(flags, data.version(), ruleScope).localFor(FlagDomain.WORLD).value(pvp));
        ruleDraft.cycle(data.version(), ruleScope.localFor(FlagDomain.WORLD), pvp);
        assertEquals(DENY, ruleDraft.applyTo(flags, data.version(), ruleScope).localFor(FlagDomain.WORLD).value(pvp));
        ruleDraft.cycle(data.version(), ruleScope.localFor(FlagDomain.WORLD), pvp);
        assertEquals(INHERIT, ruleDraft.applyTo(flags, data.version(), ruleScope).localFor(FlagDomain.WORLD).value(pvp));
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
    void groupsFollowFlagOrderAndIncludeParentsOfVisibleChildrenOnce() {
        for (var scope : TargetScope.values()) {
            var visible = flags.policy(MAIN_WORLD).visible(scope);
            var expected = flags.orderedFlags().stream()
                    .filter(f -> flags.policy(MAIN_WORLD).visible(scope, f)).toList();
            assertEquals(expected, visible.flags());
            assertEquals(flags.orderedFlags().stream().filter(group -> group.parentKey().isEmpty())
                    .map(group -> group.key()).filter(key -> expected.stream().anyMatch(f ->
                            key.equals(f.key()) || key.equals(f.parentKey()))).toList(), visible.groups());
        }
        assertFalse(flags.policy(MAIN_WORLD).visible(TargetScope.RULE, flags.requireFlag("environment")));
        assertEquals(List.of("environment"), flags.policy(MAIN_WORLD).visible(TargetScope.RULE).groups());
        assertFalse(flags.policy(MAIN_WORLD).visible(TargetScope.VISITOR).groups().contains("sky_bank:funds"));
    }

    @Test
    void newIslandsSeedIndependentTemplatesAcrossWorlds() {
        assertEquals(Set.of("manager", "admin", "builder", "member", "coop"), data.templates().keySet());
        assertEquals("owner", data.template(owner));
        for (String key : data.templates().keySet()) {
            data.members().put(actor, new IslandData.Member(key, TriStateBitSet.EMPTY));
            var access = new IslandAccessSnapshot(data, flags.requireLive());
            assertEquals(key, access.rank(actor).template());
            assertEquals(Set.of("manager", "admin").contains(key), access.allowedIsland(actor, "assign"), key);
            assertEquals(key.equals("manager"), access.allowedIsland(actor, "upgrade"), key);
            assertEquals(Set.of("manager", "member").contains(key),
                    access.allowedIsland(actor, "sky_bank:deposit"), key);
            assertFalse(access.allowedIsland(actor, "sky_bank:spend"), key);
            assertFalse(access.allowedIsland(actor, "sky_bank:withdraw"), key);
            for (int i = 0; i < 2; i++) {
                assertTrue(access.allowed(actor, i, "break"), key);
                assertTrue(access.allowed(actor, i, "container"), key);
                assertTrue(access.allowed(actor, i, "trade"), key);
                assertFalse(access.allowed(actor, i, "spawner"), key);
                assertTrue(access.allowed(actor, i, "home"), key);
            }
        }
    }

    @Test
    void guestPresetOnlyOpensTheSelectedDimension() {
        var guest = UUID.randomUUID();
        flags.preset(data, MAIN_WORLD, "guest");
        var access = new IslandAccessSnapshot(data, flags.requireLive());
        assertTrue(access.mayEnter(0, guest));
        assertFalse(access.mayEnter(1, guest));
        assertTrue(access.allowed(guest, 0, "trade"));
        assertTrue(access.allowed(guest, 0, "fish"));
        for (String flag : List.of("place", "break", "container", "sign", "sky_bank:deposit")) {
            assertFalse(access.allowed(guest, 0, flag), flag);
        }
    }

    @Test
    void financialRightsStayIndependentOfManagementAndTravel() {
        data.members().put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY.with(flags.id("manage"), ALLOW)));
        data.world(MAIN_WORLD).members().put(actor, TriStateBitSet.EMPTY.with(flags.id("travel"), ALLOW));
        assertTrue(flags.allowedIsland(data, actor, "sky_bank:deposit"));
        assertFalse(flags.allowedIsland(data, actor, "sky_bank:withdraw"));
        assertFalse(flags.allowedIsland(data, actor, "sky_bank:spend"));
        assertFalse(flags.policy(MAIN_WORLD).editable(TargetScope.VISITOR, flags.requireFlag("sky_bank:funds")));
        assertFalse(PermissionScope.of(flags, data, MAIN_WORLD, "coop").explain(flags.requireFlag("sky_bank:deposit")).allowed());
        UUID collaborator = UUID.randomUUID();
        data.coops().put(collaborator, new IslandData.Coop(Long.MAX_VALUE, false, "member", UUID.randomUUID(), 1L, false, false));
        assertFalse(flags.allowedIsland(data, collaborator, "sky_bank:deposit"));
        assertTrue(flags.allowed(data, MAIN_WORLD, collaborator, "place"));
        for (var player : List.of(collaborator, actor, owner, UUID.randomUUID())) {
            var rank = new IslandAccessSnapshot(data, flags.requireLive()).rank(player);
            assertEquals(data.template(player), rank.template());
            assertEquals(data.priority(player), rank.priority());
            boolean both = flags.allowed(data, MAIN_WORLD, player, "place")
                    && flags.allowed(data, MAIN_WORLD, player, "sky_bank:deposit");
            assertEquals(both, flags.policy(MAIN_WORLD).denied(data, MAIN_WORLD, player, flags.requireFlag("place"), flags.requireFlag("sky_bank:deposit")) == null);
            assertEquals(both, flags.policy(MAIN_WORLD).denied(data, MAIN_WORLD, player, flags.requireFlag("sky_bank:deposit"), flags.requireFlag("place")) == null);
        }
        assertFalse(flags.allowed(data, MAIN_WORLD, owner, "pvp"));
        assertTrue(flags.allowed(data, MAIN_WORLD, owner, "visitor_safe"));
        assertTrue(flags.allowedIsland(data, actor, "permissions"));
        PermissionCommands.validate(data, actor, 7, flags);
        assertThrows(SkyProblem.class, () -> PermissionCommands.validate(data, owner, 6, flags));
    }

    @Test
    void indexedAccessSurvivesEvictionAndKeepsEmptyRowsDistinctFromMissingOnes() {
        var dir = new IslandGridDirectory(new com.aether.sky.domain.SpiralGrid(32, 31), flags);
        var coop = UUID.randomUUID();
        var expired = UUID.randomUUID();
        data.coops().put(coop, new IslandData.Coop(Long.MAX_VALUE, false, "coop", UUID.randomUUID(), 1L, false, false));
        data.coops().put(expired, new IslandData.Coop(1L, false, "coop", UUID.randomUUID(), 1L, false, false));
        data.world(NETHER_WORLD).setRules(TriStateBitSet.EMPTY);
        data.world(NETHER_WORLD).setLocked(true);
        data.removeMember(actor);
        data.bans().add(actor);
        dir.update(data, java.util.Set.of(), new IslandAccessSnapshot(data, flags.requireLive()));
        dir.publish();
        var before = dir.atEntry(0, 0);
        assertTrue(before.access().allowed(owner, 0, "place"));
        dir.setFrozen(data.id(), true);
        assertTrue(dir.entry(data.id()).frozen());
        dir.setFrozen(data.id(), false);
        dir.evict(data.id(), data);
        var cold = dir.atEntry(0, 0);
        assertNull(cold.hot());
        assertSame(before.access(), cold.access());
        assertTrue(cold.access().allowed(owner, 0, "place"));
        assertFalse(cold.access().mayEnter(1, actor));
        assertTrue(cold.access().mayEnter(1, coop));
        assertFalse(cold.access().mayEnter(1, expired));
        assertTrue(flags.policy(0).rule(Key.WATER_FLOW).allows(cold.access(), 0));
        assertFalse(flags.policy(1).rule(Key.WATER_FLOW).allows(cold.access(), 1));
        assertTrue(flags.policy(2).rule(Key.WATER_FLOW).allows(cold.access(), 2));
        var next = data.copy();
        next.advanceVersion();
        next.world(MAIN_WORLD).setRules(TriStateBitSet.EMPTY.with(flags.id("water_flow"), DENY));
        dir.update(next, data.members().keySet(), dir.project(data, next));
        assertFalse(flags.policy(0).rule(Key.WATER_FLOW).allows(dir.entry(data.id()).access(), 0));
        assertTrue(flags.policy(0).rule(Key.WATER_FLOW).allows(before.access(), 0));
        assertNull(dir.atEntry(32, 0));
        assertNull(dir.atEntry(33, 0));
    }

    @Test
    void worldPermissionReadsAnIslandParentEvenAsTheSecondaryFlag() {
        var access = data.world(MAIN_WORLD);
        var local = TriStateBitSet.EMPTY.with(flags.id("sethome"), ALLOW).with(flags.id("place"), ALLOW);
        access.members().put(actor, local);
        var member = data.templates().get("member");
        var blocked = new PermissionTemplate(member.name(), member.priority(), member.bits().with(flags.id("manage"), DENY), member.worlds());
        data.putTemplate("member", blocked);
        assertFalse(flags.allowed(data, MAIN_WORLD, actor, "sethome"));
        var home = flags.requireFlag("sethome");
        var place = flags.requireFlag("place");
        var policy = flags.policy(MAIN_WORLD);
        assertSame(home, policy.denied(data, MAIN_WORLD, actor, place, home));
        data.putTemplate("member", member);
        assertNull(policy.denied(data, MAIN_WORLD, actor, place, home));
    }

    @Test
    void twoWorldChecksUseOnePolicyAndBothEnds() {
        var main = data.world(MAIN_WORLD);
        var nether = data.world(NETHER_WORLD);
        main.members().put(actor, TriStateBitSet.EMPTY.with(flags.id("sethome"), ALLOW));
        nether.members().put(actor, TriStateBitSet.EMPTY.with(flags.id("sethome"), DENY));
        assertTrue(flags.allowedAt(data, actor, "sethome", MAIN_WORLD, MAIN_WORLD));
        assertFalse(flags.allowedAt(data, actor, "sethome", MAIN_WORLD, NETHER_WORLD));
        assertFalse(flags.allowedAt(data, actor, "sethome", NETHER_WORLD, MAIN_WORLD));
        main.members().put(actor, TriStateBitSet.EMPTY.with(flags.id("bucket"), ALLOW).with(flags.id("break"), DENY));
        assertFalse(new IslandAccessSnapshot(data, flags.requireLive()).allowedBoth(actor, 0, "bucket", "break"));
        assertTrue(new IslandAccessSnapshot(data, flags.requireLive()).allowedBoth(owner, 0, "bucket", "break"));
    }

    @Test
    void reloadBindsRulesAndPermissionsTogetherAndKeepsTheFirstFailure() {
        var previous = flags.policy(MAIN_WORLD);
        var directory = new IslandGridDirectory(new com.aether.sky.domain.SpiralGrid(32, 31), flags);
        directory.index(data, false);
        directory.publish();
        var original = directory.entry(data.id()).access();
        var access = data.world(MAIN_WORLD);
        var cfg = PermissionPolicyConfig.parse(YamlLoader.parseString("""
                global:
                  forced: {environment: DENY, manage: DENY, spawner: DENY}
                worlds:
                  sky_islands:
                    forced: {water_flow: ALLOW, sethome: ALLOW}
                """), new ConfigDiagnostics());
        try (var io = new BackgroundIoExecutor("reload", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            var files = new IslandPermissions.PolicyFiles(cfg, ProtectionRuleConfig.standard());
            var next = db.read(s -> flags.preparePolicy(files, t, s));
            var compiled = IslandGridDirectory.prepare(next, add -> add.accept(data));
            directory.install(flags.requireLive(), compiled, p -> assertSame(next, p));
        }
        var policy = flags.policy(MAIN_WORLD);
        assertSame(policy, flags.policy(0));
        var projection = directory.atEntry(0, 0).access();
        assertSame(projection, directory.entry(data.id()).access());
        assertSame(policy, projection.policy(0));
        assertTrue(original.allowed(owner, 0, "sethome"));
        assertFalse(projection.allowed(owner, 0, "sethome"));
        assertTrue(previous.rule(Key.WATER_FLOW).allows(original, 0));
        assertFalse(policy.rule(Key.WATER_FLOW).allows(projection, 0));
        assertTrue(previous.classifier().unrestricted(previous.owner(), 0, ActionSlot.BREAK));
        assertFalse(policy.classifier().unrestricted(policy.owner(), 0, ActionSlot.BREAK));
        assertFalse(policy.classifier().unrestricted(policy.owner(), 0, ActionSlot.PHYSICAL));
        assertTrue(policy.classifier().unrestricted(policy.owner(), 0, ActionSlot.PLACE));
        assertTrue(previous.rule(ActionTargetClassifier.Key.WATER_FLOW).allows(data.world(MAIN_WORLD).rules()));
        assertFalse(policy.rule(ActionTargetClassifier.Key.WATER_FLOW).allows(data.world(MAIN_WORLD).rules()));
        assertFalse(flags.allowed(data, MAIN_WORLD, owner, "water_flow"));
        assertFalse(flags.allowed(data, MAIN_WORLD, owner, "sethome"));
        var explained = PermissionScope.of(flags, data, MAIN_WORLD, "rule").explain(flags.requireFlag("water_flow"));
        assertFalse(explained.allowed());
        assertEquals("environment", explained.parent());
        assertFalse(flags.policy(MAIN_WORLD).editable(TargetScope.RULE, flags.requireFlag("fire")));
        var first = flags.requireFlag("place");
        var second = flags.requireFlag("spawner");
        access.members().put(actor, TriStateBitSet.EMPTY.with(first.id(), DENY));
        assertSame(first, policy.denied(data, MAIN_WORLD, actor, first, second));
        assertSame(second, policy.denied(data, MAIN_WORLD, owner, first, second));
        access.members().put(actor, TriStateBitSet.EMPTY.with(first.id(), ALLOW));
        assertSame(second, policy.denied(data, MAIN_WORLD, actor, first, second));
        access.members().put(actor, TriStateBitSet.EMPTY.with(first.id(), ALLOW).with(first.parent(), DENY));
        assertSame(first, policy.denied(data, MAIN_WORLD, actor, first, second));
    }

    @Test
    void restartKeepsIdsAndRejectsReparentingExistingPermissions() {
        try (var io = new BackgroundIoExecutor("flag-restart", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var tables = new SkySchema(db);
            tables.migrate();
            var reloaded = PermissionFixture.create();
            reloaded.registerIsland("sky_bank:funds", "", true, false);
            reloaded.registerIsland("sky_bank:spend", "sky_bank:funds", true, false);
            db.writeTransactionVoid(s -> reloaded.persist(tables, s));
            assertEquals(flags.id("sky_bank:spend"), reloaded.id("sky_bank:spend"));
            var changed = PermissionFixture.create();
            changed.registerIsland("sky_bank:spend", "manage", true, false);
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> changed.persist(tables, s)));
        }
    }

    @Test
    void descriptionsAgreeWithAuthorizationAcrossScopesAndOverrides() {
        var spatial = TriStateBitSet.EMPTY.with(flags.id("build"), ALLOW).with(flags.id("container"), ALLOW);
        data.putTemplate("member", new PermissionTemplate("member", 100,
                TriStateBitSet.EMPTY.with(flags.id("invite"), ALLOW).with(flags.id("team"), DENY),
                java.util.Map.of(MAIN_WORLD, spatial)));
        data.world(MAIN_WORLD).members().put(actor, TriStateBitSet.EMPTY.with(flags.id("spawner"), ALLOW));
        var member = PermissionScope.of(flags, data, MAIN_WORLD, actor.toString());
        assertEquals("personal", member.explain(flags.requireFlag("spawner")).source());
        assertEquals("team", member.explain(flags.requireFlag("invite")).conflict());
        assertEquals("template", member.explain(flags.requireFlag("place")).source());
        assertEquals("build", member.explain(flags.requireFlag("place")).parent());
        for (var flag : flags.orderedFlags()) {
            String key = flag.key();
            if (flags.policy(MAIN_WORLD).editable(TargetScope.MEMBER, flag)) {
                assertEquals(flags.allowed(data, MAIN_WORLD, actor, key), member.explain(flag).allowed(), key);
            }
        }
        for (String preset : List.of("friends", "private", "tour", "market")) {
            flags.preset(data, MAIN_WORLD, preset);
            var visitor = PermissionScope.of(flags, data, MAIN_WORLD, "visitor");
            for (var flag : flags.orderedFlags()) {
                String key = flag.key();
                if (flags.policy(MAIN_WORLD).editable(TargetScope.VISITOR, flag)) {
                    assertEquals(flags.allowed(data, MAIN_WORLD, UUID.randomUUID(), key), visitor.explain(flag).allowed(), key);
                }
            }
        }
    }

    @Test
    void packedPermissionsAgreeWithTransactionalChecksAcrossAllDimensions() {
        var temporary = UUID.randomUUID();
        var banned = UUID.randomUUID();
        data.coops().put(temporary, new IslandData.Coop(Long.MAX_VALUE, false, "member", UUID.randomUUID(), 1L, false, false));
        data.bans().add(banned);
        data.world(NETHER_WORLD).members().put(actor, TriStateBitSet.EMPTY.with(flags.id("break"), DENY));
        data.world(NETHER_WORLD).setLocked(true);
        var state = flags.requireLive();
        var access = new IslandAccessSnapshot(data, state);
        for (int i = 0; i < state.dimensions().size(); i++) {
            var world = state.dimensions().get(i);
            for (var id : List.of(owner, actor, temporary, banned, UUID.randomUUID())) {
                for (var f : flags.orderedFlags()) {
                    assertEquals(flags.allowed(data, world, id, f.key()), access.allowed(id, i, f.key()),
                            () -> world + " " + id + " " + f.key());
                }
            }
        }
    }

    @Test
    void changingOneTemplateRebindsMembersAndTemporaryGrantsTogether() {
        UUID temp = UUID.randomUUID();
        data.coops().put(temp, new IslandData.Coop(Long.MAX_VALUE, false, "member", UUID.randomUUID(), 1L, false, false));
        var original = new IslandAccessSnapshot(data, flags.requireLive());
        var next = data.copy();
        PermissionScope.of(flags, next, MAIN_WORLD, "member").withFlag(flags.requireFlag("build"), DENY).store(next);
        var current = new IslandAccessSnapshot(next, flags.requireLive());
        for (var subject : List.of(actor, temp)) {
            assertTrue(original.allowed(subject, 0, "break"));
            assertFalse(current.allowed(subject, 0, "break"));
            assertTrue(current.allowed(subject, 1, "break"));
        }
        assertTrue(current.allowedIsland(actor, "sky_bank:deposit"));
        assertFalse(current.allowedIsland(temp, "sky_bank:deposit"));
    }

    @Test
    void namesAndTemplatesCannotEscapeIslandScope() {
        assertEquals("a-b_2", PermissionScope.requireName("a-b_2"));
        assertEquals("a".repeat(24), PermissionScope.requireName("a".repeat(24)));
        for (String invalid : List.of("", "a".repeat(25), "../escape", "a b", "a|b")) {
            assertThrows(SkyProblem.class, () -> PermissionScope.requireName(invalid));
        }
        assertThrows(SkyProblem.class, () -> PermissionScope.of(flags, data, MAIN_WORLD, "owner"));
        data.putTemplate("owner", data.requireTemplate("member"));
        assertThrows(IllegalStateException.class, data::validate);
    }

    @Test
    void cachedHotFlagsAndOwnerPrecedenceWork() {
        assertNotNull(flags.flag("water_flow"));
        assertNotNull(flags.flag("pistons"));
        assertNotNull(flags.flag("visitor_keep"));
        assertTrue(flags.policy(MAIN_WORLD).rule(ActionTargetClassifier.Key.WATER_FLOW).allows(data.world(MAIN_WORLD).rules()));
        assertTrue(flags.policy(MAIN_WORLD).rule(ActionTargetClassifier.Key.VISITOR_KEEP).allows(data.world(MAIN_WORLD).rules()));
        assertTrue(flags.allowed(data, MAIN_WORLD, owner, "break"));
        data.bans().add(owner);
        assertThrows(IllegalStateException.class, data::validate);
    }

    @Test
    void dialogsAndPanelsCompileCleanlyAcrossLocales() {
        Path resources = Path.of("src/main/resources");
        for (String locale : List.of("zh_cn", "en_us")) {
            var labels = YamlLoader.loadFile(resources.resolve("lang/" + locale + "/views.yml"));
            var opts = new YamlLoadOptions(ConfigInterpolator.of(k -> labels.string(k, null)), true);
            for (String view : List.of("coop", "filter", "template-edit", "profile", "addhome", "homeedit")) {
                var diag = new ConfigDiagnostics();
                var parsed = YamlLoader.loadFile(view, resources.resolve("views/dialogs/" + view + ".yml"), opts, diag);
                diag.throwIfErrors(locale + ":" + view);
                var compiled = assertInstanceOf(DialogTemplate.class, ViewTemplates.parse(parsed));
                if ("coop".equals(view)) assertTrue(compiled.sourceIds().contains("sky:coop_templates"));
            }
            for (String panel : List.of("perms", "advanced", "permission-editor", "team", "invite", "hub")) {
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

    @Test void delegatedEditsRespectTheLadderAndRecheckDemotion() {
        data.members().put(actor, new IslandData.Member("manager", TriStateBitSet.EMPTY));
        PermissionCommands.validate(data, actor, 7, flags);
        assertTrue(PermissionCommands.editable(data, actor, "member", null));
        assertTrue(PermissionCommands.editable(data, actor, "rule", null));
        assertFalse(PermissionCommands.editable(data, actor, "manager", null));
        assertFalse(PermissionCommands.editable(data, actor, actor.toString(), actor));
        assertFalse(PermissionCommands.editable(data, actor, owner.toString(), owner));
        data.members().put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
        assertThrows(SkyProblem.class, () -> PermissionCommands.validate(data, actor, 7, flags));
        assertFalse(PermissionCommands.editable(data, actor, "member", null));
    }

    @Test
    void renewalPreservesTermsAndCannotBypassCapacityOrExpiry() {
        var policy = new com.aether.sky.app.config.SkyConfig.CoopPolicy(false, false, true);
        var limits = new com.aether.sky.app.config.SkyConfig.Limits(4, 16, 300, 2, "manager", true, policy);
        UUID helper = UUID.randomUUID();
        CoopGrants.policy(data, "team", "on");
        assertThrows(SkyProblem.class, () -> CoopGrants.grant(new String[]{"x", "0"}, owner, helper, data, limits, 1, id -> false));
        CoopGrants.grant(new String[]{"x", "30m", "true"}, owner, helper, data, limits, 1, id -> true);
        var first = data.coops().get(helper);
        assertTrue(first.revoke(true, true));
        assertFalse(first.revoke(true, false));
        assertThrows(SkyProblem.class, () -> CoopGrants.grant(new String[]{"x", "+30m"}, owner, helper, data, limits, 1, owner::equals));
        CoopGrants.policy(data, "team", "off");
        CoopGrants.grant(new String[]{"x", "+30m"}, owner, helper, data, limits, 1, id -> true);
        assertEquals(first.revise(first.expires() + 1_800_000L, "coop"), data.coops().get(helper));
        assertThrows(SkyProblem.class, () -> CoopGrants.grant(new String[]{"y"}, owner, UUID.randomUUID(), data, limits, 1, id -> true));
        CoopGrants.grant(new String[]{"x", "0"}, owner, helper, data, limits, 1, id -> true);
        assertEquals(Long.MAX_VALUE, data.coops().get(helper).expires());
        assertThrows(SkyProblem.class, () -> CoopGrants.grant(new String[]{"x", "+30m"}, owner, helper, data, limits, 1, id -> true));
        assertThrows(SkyProblem.class, () -> CoopGrants.expiry("3d", 0, 2));
        assertThrows(SkyProblem.class, () -> CoopGrants.expiry("bad", 0, 2));
    }

    @Test
    void visitorSpotIsSeparateFromMemberHomesAndResetClearsBoth() {
        var spot = new com.aether.sky.api.IslandSpot(MAIN_WORLD, 0, 80, 0, 0, 0);
        data.homes().put("main", spot);
        assertTrue(data.addsMemberHome("cave"));
        assertFalse(data.addsMemberHome("main"));
        assertFalse(data.addsMemberHome(IslandData.VISIT_HOME));
        data.homes().put(IslandData.VISIT_HOME, spot);
        data.meta().put("primary", "other");
        var outsider = UUID.randomUUID();
        assertEquals(1, data.homeCount());
        assertEquals("other", data.defaultHome(true));
        assertTrue(flags.canUseHome(data, IslandData.VISIT_HOME, MAIN_WORLD, outsider, false, false));
        assertFalse(flags.canUseHome(data, "other", MAIN_WORLD, outsider, false, false));
        assertFalse(flags.canUseHome(data, IslandData.VISIT_HOME, MAIN_WORLD, actor, true, false));
        data.resetHomes(spot);
        assertEquals("main", data.defaultHome(false));
        assertEquals(java.util.Map.of("main", spot), data.homes());
    }

    @Test
    void richNamesKeepRawAndPlainRepresentationsWithoutInteractiveEvents() {
        String name = IslandSettingsCommands.checkedName("<green>Forest</green>");
        data.rename(name);
        assertEquals("Forest", data.view().name());
        assertEquals(name, data.view().rawName());
        assertEquals(name, data.copy().name());
        assertThrows(SkyProblem.class, () -> IslandSettingsCommands.checkedName("a\nb"));
        assertThrows(SkyProblem.class, () -> IslandSettingsCommands.checkedName("<red>" + "x".repeat(33)));
        assertThrows(SkyProblem.class, () -> IslandSettingsCommands.checkedName("<green></green>"));
        data.rename(IslandSettingsCommands.checkedName("<click:run_command:'/op'>x"));
        assertNull(data.view().displayName().clickEvent());
    }

    @Test
    void commandRootsRejectDuplicatesAndMalformedAliases() {
        assertThrows(IllegalArgumentException.class, () -> new com.aether.sky.app.config.SkyConfig.Commands(
                "home", List.of("is"), "is", List.of()));
        assertThrows(IllegalArgumentException.class, () -> new com.aether.sky.app.config.SkyConfig.Commands(
                "my island", List.of(), "asky", List.of()));
        assertEquals(1, IslandCommands.page(new String[]{"team"}, 1));
        assertEquals(3, IslandCommands.page(new String[]{"addons", "3"}, 1));
        assertThrows(SkyProblem.class, () -> IslandCommands.page(new String[]{"2", "3"}, 0));
    }
}

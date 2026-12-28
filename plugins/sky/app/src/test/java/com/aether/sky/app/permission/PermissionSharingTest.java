package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.api.Island;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;
import static org.junit.jupiter.api.Assertions.*;

final class PermissionSharingTest {
    private final UUID player = UUID.randomUUID();
    private final UUID guest = UUID.randomUUID();
    private final UUID helper = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final IslandPermissions flags = PermissionFixture.create();
    @TempDir Path folder;

    @BeforeEach void setUp() {
        flags.registerIsland("bank:member", "", true, true);
        flags.registerIsland("bank:shared", "", false, true);
        try (var io = new BackgroundIoExecutor("permissions", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("policy.db"), "sky"), io)) {
            var tables = new SkySchema(db);
            tables.migrate();
            db.writeTransactionVoid(s -> flags.persist(tables, s));
        }
    }

    private IslandData island() {
        var view = new Island(UUID.randomUUID(), UUID.randomUUID(), "island",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        var data = new IslandData(view, IslandStatus.ACTIVE, 0, "test", 0);
        flags.initialize(data, flags.requireLive().dimensions());
        data.members().put(player, new IslandData.Member("member", EMPTY));
        data.members().put(other, new IslandData.Member("manager", EMPTY));
        data.coops().put(helper, new IslandData.Coop(Long.MAX_VALUE, false, "member", UUID.randomUUID(), 1L, false, false));
        return data;
    }

    private IslandAccessSnapshot snapshot(IslandData data) {
        return new IslandAccessSnapshot(data, flags.requireLive());
    }

    @Test void coldVisitLookupOnlyNeedsHomesForGuestsWithMixedWorldLocks() {
        var initial = island();
        initial.worlds().values().forEach(world -> world.setLocked(false));
        var original = snapshot(initial);
        assertEquals(Boolean.TRUE, original.uniformEntry(guest));
        var next = initial.copy();
        next.world("sky_nether").setLocked(true);
        var updated = original.revise(initial, next);
        assertNull(updated.uniformEntry(guest));
        assertEquals(Boolean.TRUE, updated.uniformEntry(helper));
        assertEquals(Boolean.TRUE, updated.uniformEntry(player));
        next.worlds().values().forEach(world -> world.setLocked(true));
        assertEquals(Boolean.FALSE, snapshot(next).uniformEntry(guest));
        initial.bans().add(guest);
        assertEquals(Boolean.FALSE, snapshot(initial).uniformEntry(guest));
    }

    @Test void identicalSourceAndEffectiveRightsKeepTheirOwnMetadataAndExpiry() {
        var a = island();
        var b = island();
        var base = snapshot(a);
        var same = snapshot(b);
        assertSame(a.templates(), b.templates());
        assertSame(base.permissions(player), same.permissions(player));
        assertSame(base.rank(player), same.rank(player));
        assertSame(base.permissions(guest), same.permissions(guest));
        assertSame(base.permissions(helper), same.permissions(helper));
        assertTrue(base.allowedIsland(player, "bank:member"));
        assertFalse(base.allowedIsland(helper, "bank:member"));
        var template = b.requireTemplate("member");
        b.putTemplate("artisan", new PermissionTemplate("工匠", 347, template.bits(), template.worlds()));
        b.members().put(player, new IslandData.Member("artisan", EMPTY));
        b.coops().put(helper, new IslandData.Coop(1, false, "member", UUID.randomUUID(), 1L, false, false));
        var edited = snapshot(b);
        assertSame(base.permissions(player), edited.permissions(player));
        assertEquals("artisan", edited.rank(player).template());
        assertEquals(347, edited.rank(player).priority());
        assertEquals("工匠", edited.name(player));
        assertEquals("member", base.name(player));
        assertFalse(base.visitor(helper));
        assertTrue(edited.visitor(helper));
        assertFalse(a.templates().containsKey("artisan"));
    }

    @Test void policyChangeAndDifferentPersonalOverridesNeverBorrowOldRights() {
        var a = island();
        var original = snapshot(a);
        var b = a.copy();
        var denied = EMPTY.with(flags.id("break"), DENY);
        b.world("sky_nether").members().put(player, denied);
        var personal = original.revise(a, b);
        assertTrue(original.allowed(player, 1, "break"));
        assertFalse(personal.allowed(player, 1, "break"));
        assertTrue(personal.allowed(player, 0, "break"));
        assertSame(original.permissions(other), personal.permissions(other));
        assertSame(original.permissions(helper), personal.permissions(helper));
        var files = new IslandPermissions.PolicyFiles(PermissionPolicyConfig.parse(
                YamlLoader.parseString("global: {forced: {build: DENY}}"), new ConfigDiagnostics()), ProtectionRuleConfig.standard());
        try (var io = new BackgroundIoExecutor("reload", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("policy.db"), "sky"), io)) {
            var candidate = db.readSnapshot(s -> flags.preparePolicy(files, new SkySchema(db), s));
            var updated = new IslandAccessSnapshot(a, candidate);
            assertFalse(updated.allowed(player, 0, "break"));
            assertFalse(updated.allowed(a.owner(), 0, "break"));
            assertSame(updated.permissions(player), new IslandAccessSnapshot(b, candidate).permissions(player));
            assertTrue(original.allowed(player, 0, "break"));
            assertNotSame(original.permissions(guest), updated.permissions(guest));
        }
    }

    @Test void equalHashesCannotMergeDifferentPersonalGrants() {
        var data = island();
        int bit = flags.id("break");
        var deny = EMPTY.with(bit, DENY);
        var otherBit = EMPTY.with(bit ^ 16, DENY);
        assertEquals(deny.hashCode(), otherBit.hashCode());
        data.world("sky_end").members().put(player, deny);
        var first = snapshot(data);
        var edit = data.copy();
        edit.world("sky_end").members().put(player, otherBit);
        var second = compare(first, data, edit);
        assertFalse(first.allowed(player, 2, "break"));
        assertTrue(second.allowed(player, 2, "break"));
    }

    @Test void addingAWorldUsesItsSeedsWithoutChangingThePreviousRevision() {
        var data = island();
        data.worlds().clear();
        flags.initialize(data, List.of("sky_islands"));
        var first = snapshot(data);
        var edit = data.copy();
        flags.ensureWorld(edit, "sky_end").setRules(EMPTY);
        var second = compare(first, data, edit);
        assertNull(data.world("sky_end"));
        assertFalse(data.requireTemplate("member").worlds().containsKey("sky_end"));
        var restore = edit.copy();
        restore.world("sky_end").setRules(island().world("sky_end").rules());
        compare(second, edit, restore);
    }

    @Test void changesMatchTransactionDecisionsAndLeaveEarlierSnapshotsUntouched() {
        var a = island();
        var base = snapshot(a);
        var b = a.copy();
        var source = a.requireTemplate("member");
        var layer = source.world("sky_nether").with(flags.id("break"), DENY);
        b.putTemplate("member", source.withWorld("sky_nether", layer));
        var edited = compare(base, a, b);
        assertTrue(base.allowed(player, 1, "break"));
        assertFalse(edited.allowed(player, 1, "break"));
        assertSame(base.permissions(other), edited.permissions(other));
        var c = b.copy();
        var target = c.world("sky_end");
        target.setLocked(!target.locked());
        target.setRules(target.rules().with(flags.id("fire"), ALLOW).with(flags.id("water_flow"), DENY));
        var changedRules = compare(edited, b, c);
        assertSame(edited.permissions(player), changedRules.permissions(player));
        assertSame(edited.members(), changedRules.members());
        assertNotEquals(edited.locked(2), changedRules.locked(2));
        var d = c.copy();
        d.world("sky_end").setRules(EMPTY);
        var legacy = d.copy();
        legacy.transferOwner(c.owner(), other, "missing-custom-template");
        assertEquals("manager", legacy.template(c.owner()));
        d.transferOwner(c.owner(), other, "manager");
        assertEquals("manager", d.template(c.owner()));
        d.members().put(player, new IslandData.Member("manager", EMPTY.with(flags.id("manage"), DENY)));
        d.coops().remove(helper);
        d.bans().add(helper);
        compare(changedRules, c, d);
        var unused = a.copy();
        unused.deleteTemplate("builder");
        assertSame(base, base.revise(a, unused));
    }

    private IslandAccessSnapshot compare(IslandAccessSnapshot old, IslandData before, IslandData data) {
        data.validate();
        var next = old.revise(before, data);
        var ids = new HashSet<>(data.members().keySet());
        ids.addAll(List.of(helper, guest, player, other, before.owner()));
        for (var id : ids) {
            assertEquals(data.template(id), next.rank(id).template());
            assertEquals(data.priority(id), next.rank(id).priority());
            assertEquals(data.bans().contains(id), next.banned(id));
            for (int i = 0; i < flags.requireLive().dimensions().size(); i++) {
                String key = flags.requireLive().dimensions().get(i);
                assertEquals(flags.mayEnter(data, key, id), next.mayEnter(i, id));
                for (var flag : flags.orderedFlags()) {
                    assertEquals(flags.allowed(data, key, id, flag.key()), next.allowed(id, i, flag.key()), flag.key());
                }
            }
        }
        return next;
    }

    @Test void temporaryGrantsUseOnlyShareableFlagsAndVisitorsNeverInheritFinanceRights() {
        var data = island();
        var access = snapshot(data);
        assertTrue(access.allowedIsland(player, "bank:member"));
        assertFalse(access.allowedIsland(helper, "bank:member"));
        assertTrue(access.allowedIsland(helper, "bank:shared"));
        assertFalse(access.allowedIsland(guest, "bank:shared"));
        data.coops().clear();
        assertFalse(snapshot(data).allowedIsland(helper, "bank:shared"));
    }
}

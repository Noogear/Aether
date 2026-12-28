package com.aether.sky.app.permission;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.SpiralGrid;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class IslandAccessSnapshotTest {
    @Test
    void rankAndPermissionComeFromTheSameNonVisitorGrant(@TempDir Path folder) {
        var flags = PermissionFixture.loaded(folder);
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo",
                new Island.Area(0, 0, 32, 3, 15, 80), "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 0, "test", 0);
        flags.initialize(data, List.of("sky_islands"));
        var helper = UUID.randomUUID();
        var banned = UUID.randomUUID();
        var expired = UUID.randomUUID();
        data.coops().put(helper, new IslandData.Coop(Long.MAX_VALUE, false, "manager", null, 0, false, false));
        data.coops().put(expired, new IslandData.Coop(1, false, "manager", null, 0, false, false));
        data.bans().add(banned);
        var view = new IslandAccessSnapshot(data, flags.requireLive());
        assertEquals("owner", view.authorizedRank(island.owner(), "upgrade", false).template());
        assertEquals("manager", view.authorizedRank(helper, "upgrade", true).template());
        assertEquals(data.priority(helper), view.authorizedRank(helper, "upgrade", true).priority());
        assertNull(view.authorizedRank(helper, "upgrade", false));
        assertNull(view.authorizedRank(helper, "break", true));
        assertNull(view.authorizedRank(expired, "upgrade", true));
        assertNull(view.authorizedRank(banned, "upgrade", true));
        assertNull(view.authorizedRank(UUID.randomUUID(), "upgrade", true));
    }

    @Test
    void projectionIsIndependentAndCannotReplaceANewerRevision(@TempDir Path folder) {
        var flags = PermissionFixture.loaded(folder);
        var member = UUID.randomUUID();
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo",
                new Island.Area(0, 0, 32, 3, 15, 80), "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 0, "test", 0);
        flags.initialize(data, List.of("sky_islands"));
        data.members().put(member, new IslandData.Member("member", TriStateBitSet.EMPTY));
        var dir = new IslandGridDirectory(new SpiralGrid(32, 15), flags);
        var state = flags.requireLive();
        dir.index(data, false);
        dir.publish();
        var reload = IslandGridDirectory.prepare(state, add -> add.accept(data));
        dir.install(state, reload, _ -> {
            dir.setFrozen(island.id(), true);
            dir.attach(island, data);
        });
        assertTrue(dir.entry(island.id()).frozen());
        assertSame(data, dir.entry(island.id()).hot());
        dir.setFrozen(island.id(), false);
        var stale = IslandGridDirectory.prepare(state, add -> add.accept(data));
        var original = dir.entry(island.id()).access();
        assertTrue(original.mayEnter(0, member));
        var replacement = new IslandGridDirectory(new SpiralGrid(32, 15), flags);
        replacement.index(data, false);
        replacement.publish();
        var rename = data.copy();
        rename.rename("changed");
        assertSame(original, dir.project(data, rename));
        var next = data.copy();
        next.removeMember(member);
        next.advanceVersion();
        dir.update(next, data.members().keySet(), dir.project(data, next));
        assertThrows(SkyProblem.class, () -> dir.install(state, stale, _ -> fail("Stale policy persisted")));
        assertTrue(original.allowed(member, 0, "break"));
        assertTrue(replacement.atEntry(0, 0).access().allowed(member, 0, "break"));
        assertFalse(dir.entry(island.id()).access().mayEnter(0, member));
        assertFalse(dir.entry(island.id()).access().allowed(member, 0, "break"));
    }
}

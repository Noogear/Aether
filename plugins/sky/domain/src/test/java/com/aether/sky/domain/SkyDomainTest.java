package com.aether.sky.domain;

import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.Value.*;
import static org.junit.jupiter.api.Assertions.*;

final class SkyDomainTest {
    @Test
    void consecutiveSpiralCellsNeverCollideOrTranspose() {
        SpiralGrid grid = new SpiralGrid(33, 33);
        var seen = new HashSet<Long>();
        int px = 0, pz = 0;
        for (int index = 0; index < 100_000; index++) {
            long key = grid.slot(index);
            assertTrue(seen.add(key));
            int x = PackedPos.chunkX(key), z = PackedPos.chunkZ(key);
            assertEquals(key, grid.cell(x * 33 - 16, z * 33 + 16));
            if (index != 0) assertEquals(1, Math.abs(x - px) + Math.abs(z - pz));
            px = x;
            pz = z;
        }
        assertThrows(IllegalArgumentException.class, () -> grid.checkedSize(34));
        assertThrows(IllegalArgumentException.class, () -> new SpiralGrid(8, 9));
    }

    @Test
    void permissionLayersRetainParentVetoAndProtectPeers() {
        var empty = TriStateBitSet.EMPTY;
        var template = empty.with(31, ALLOW).with(32, DENY).with(64, ALLOW);
        var role = empty.with(32, ALLOW);
        assertTrue(TriStateBitSet.allows(32, 31, empty, role, template));
        assertFalse(TriStateBitSet.allows(32, 31, role, empty.with(31, DENY), template));
        assertFalse(TriStateBitSet.allows(32, 31, empty.with(32, DENY), role, template));
        assertEquals(ALLOW, TriStateBitSet.decode(template.encode()).value(64));
        assertThrows(IllegalArgumentException.class, () -> RoleLadder.requireSuperior(100, 100, 5));
        assertThrows(IllegalArgumentException.class, () -> RoleLadder.requireSuperior(100, 1, 100));
        RoleLadder.requireSuperior(100, 10, 50);
    }

    @Test
    void coopRenewalSurvivesOldExpiryAndLogoutIsPlayerScoped() {
        var index = new CoopExpirations();
        UUID player = UUID.randomUUID(), island = UUID.randomUUID();
        var later = new CoopExpirations.Grant(island, player, 20, true);
        index.add(new CoopExpirations.Grant(island, player, 10, false));
        index.add(later);
        index.add(new CoopExpirations.Grant(UUID.randomUUID(), player, 40, false));
        index.add(new CoopExpirations.Grant(island, player, 20, true));
        assertTrue(index.expiring(5, 6).isEmpty());
        assertEquals(List.of(later), index.expiring(10, 10));
        assertTrue(index.expiring(11, 10).isEmpty());
        assertTrue(index.due(10).isEmpty());
        assertEquals(List.of(later), index.logout(player));
        assertEquals(List.of(later), index.due(20));
        assertTrue(index.logout(player).isEmpty());
        assertEquals(1, index.due(40).size());
    }

    @Test
    void locksAndLifecycle() {
        assertTrue(IslandStatus.CREATING.locksMembers());
        assertFalse(IslandStatus.ACTIVE.transition(IslandStatus.SOFT_DELETED).locksMembers());
        assertThrows(IllegalStateException.class, () -> IslandStatus.DELETED.transition(IslandStatus.ACTIVE));
    }
}

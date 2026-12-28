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
    void resolvedValuesAndExplanationsAgreeAcrossAllFourLayers() {
        var values = TriStateBitSet.Value.values();
        var layers = new TriStateBitSet[4];
        for (int state = 0; state < 81; state++) {
            int index = state;
            for (int layer = 0; layer < layers.length; layer++) {
                layers[layer] = TriStateBitSet.EMPTY.with(67, values[index % 3]);
                index /= 3;
            }
            var source = TriStateBitSet.source(67, layers[0], layers[1], layers[2], layers[3]);
            assertEquals(source.value(67), TriStateBitSet.resolve(67, layers[0], layers[1], layers[2], layers[3]));
        }
    }

    @Test
    void consecutiveSpiralCellsNeverCollideOrTranspose() {
        SpiralGrid grid = new SpiralGrid(33, 33);
        var seen = new HashSet<Long>();
        int px = 0, pz = 0;
        for (int index = 0; index < 100_000; index++) {
            long key = grid.slot(index);
            assertTrue(seen.add(key));
            int x = PackedPos.chunkX(key), z = PackedPos.chunkZ(key);
            assertEquals(index, grid.indexOf(x, z));
            assertEquals(key, grid.cell(x * 33 - 16, z * 33 + 16));
            if (index != 0) assertEquals(1, Math.abs(x - px) + Math.abs(z - pz));
            px = x;
            pz = z;
        }
        assertThrows(IllegalArgumentException.class, () -> grid.checkedSize(34));
        assertThrows(IllegalArgumentException.class, () -> new SpiralGrid(8, 9));
    }

    @Test
    void permissionLayersEqualityTrimAndCorruptBits() {
        var empty = TriStateBitSet.EMPTY;
        var template = empty.with(31, ALLOW).with(32, DENY).with(64, ALLOW);
        var personal = empty.with(32, ALLOW);
        assertTrue(TriStateBitSet.allows(
                TriStateBitSet.resolve(32, empty, personal, template, empty),
                TriStateBitSet.resolve(31, empty, personal, template, empty)));
        assertFalse(TriStateBitSet.allows(
                TriStateBitSet.resolve(32, empty, personal, empty.with(31, DENY), empty),
                TriStateBitSet.resolve(31, empty, personal, empty.with(31, DENY), empty)));
        assertFalse(TriStateBitSet.allows(
                TriStateBitSet.resolve(32, empty, empty.with(32, DENY), template, empty),
                TriStateBitSet.resolve(31, empty, empty.with(32, DENY), template, empty)));
        // Server forced layer overrides personal, template, and defaults
        assertEquals(DENY, TriStateBitSet.resolve(32, empty.with(32, DENY), empty.with(32, ALLOW), template, empty.with(32, ALLOW)));
        assertEquals(ALLOW, TriStateBitSet.resolve(32, empty, empty, empty, empty.with(32, ALLOW)));
        assertEquals(template, TriStateBitSet.decode(template.encode()));
        assertEquals(template.hashCode(), TriStateBitSet.decode(template.encode()).hashCode());
        assertEquals(empty, template.with(31, INHERIT).with(32, INHERIT).with(64, INHERIT));
        assertEquals(0, empty.with(200, ALLOW).with(200, INHERIT).encode().length);
        assertThrows(IllegalArgumentException.class, () -> TriStateBitSet.decode(new byte[]{0, 0, 0, 0, 0, 0, 0, 3}));
        assertThrows(IllegalArgumentException.class, () -> empty.value(-1));
        assertTrue(TriStateBitSet.allows(
                TriStateBitSet.resolve(5, empty, empty.with(5, ALLOW), empty, empty), INHERIT));
        assertEquals(TemplateHierarchy.Violation.HIERARCHY, TemplateHierarchy.checkSuperior(100, 100, 5));
        assertEquals(TemplateHierarchy.Violation.HIERARCHY, TemplateHierarchy.checkSuperior(100, 1, 100));
        assertEquals(TemplateHierarchy.Violation.PRIORITY, TemplateHierarchy.checkCustom(1000));
        assertEquals(TemplateHierarchy.Violation.NONE, TemplateHierarchy.checkSuperior(100, 10, 50));
    }

    @Test
    void coopRenewalCompactionAndOverflowSafeReminders() {
        var index = new CoopExpirations();
        UUID player = UUID.randomUUID(), island = UUID.randomUUID();
        var later = new CoopExpirations.Grant(island, player, 20, true, 1L);
        index.add(new CoopExpirations.Grant(island, player, 10, false, 1L));
        index.add(later);
        index.add(new CoopExpirations.Grant(UUID.randomUUID(), player, 40, false, 1L));
        index.add(new CoopExpirations.Grant(island, player, 20, true, 1L));
        assertTrue(index.expiring(5, 6).isEmpty());
        assertEquals(List.of(later), index.expiring(10, 10));
        assertTrue(index.expiring(11, 10).isEmpty());
        assertTrue(index.due(10).isEmpty());
        assertEquals(List.of(later), index.logout(player));
        assertEquals(List.of(later), index.due(20));
        assertTrue(index.logout(player).isEmpty());
        assertEquals(1, index.due(40).size());
        var keep = new CoopExpirations.Grant(island, player, 5000, false, 1L);
        index.add(keep);
        assertEquals(List.of(keep), index.expiring(4990, 20));
        for (int i = 0; i < 200; i++) index.add(new CoopExpirations.Grant(UUID.randomUUID(), player, 6000 + i, false, 1L));
        assertTrue(index.expiring(4995, 20).isEmpty());
        index.remove(island, player);
        assertEquals(200, index.due(7000).size());
    }

    @Test
    void locksAndLifecycle() {
        assertTrue(IslandStatus.CREATING.locksMembers());
        assertTrue(IslandStatus.MUTATING.locksMembers());
        assertTrue(IslandStatus.QUARANTINED.locksMembers());
        assertEquals(IslandStatus.QUARANTINED, IslandStatus.CREATING.transition(IslandStatus.QUARANTINED));
        assertEquals(IslandStatus.ACTIVE, IslandStatus.QUARANTINED.transition(IslandStatus.ACTIVE));
        assertFalse(IslandStatus.ACTIVE.transition(IslandStatus.SOFT_DELETED).locksMembers());
        assertEquals(IslandStatus.ACTIVE, IslandStatus.ACTIVE.transition(IslandStatus.MUTATING).transition(IslandStatus.ACTIVE));
        assertThrows(IllegalStateException.class, () -> IslandStatus.DELETED.transition(IslandStatus.ACTIVE));
    }

    @Test
    void permanentGrantHasNoTimerButMayEndOnLogout() {
        var index = new CoopExpirations();
        var player = UUID.randomUUID();
        var grant = new CoopExpirations.Grant(UUID.randomUUID(), player, Long.MAX_VALUE, true, 1L);
        index.add(grant);
        assertEquals(java.util.List.of(grant), index.logout(player));
        assertTrue(index.due(Long.MAX_VALUE).isEmpty());
    }
}

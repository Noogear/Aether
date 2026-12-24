package com.aether.sky.api;

import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.quest.IslandQuestBridge;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SkyApiTest {
    @Test
    void islandIdentityIgnoresVersionAndAreaExposesBounds() {
        UUID id = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        var area = new Island.Area(1, -1, 32, 4, 16, 80);
        var a = new Island(id, owner, "One", area, "classic", false, 1L);
        var b = new Island(id, owner, "Two", area.resize(6), "classic", true, 9L);
        assertTrue(a.sameIsland(b));
        assertFalse(a.sameIsland(null));
        assertEquals(30, area.minChunkX());
        assertEquals(33, area.maxChunkX());
        assertEquals(-34, area.minChunkZ());
        assertEquals(-31, area.maxChunkZ());
        assertThrows(IllegalArgumentException.class, () -> new Island.Area(0, 0, 9000, 1, 1, 80));
    }

    @Test
    void skyProblemIsStacklessAndEventsCarryActorAndCancelReason() {
        var problem = new SkyProblem("errors.denied", "build");
        assertEquals("errors.denied", problem.key());
        assertEquals(0, problem.getStackTrace().length);
        assertEquals("build", problem.values()[0]);

        UUID owner = UUID.randomUUID();
        var island = new Island(UUID.randomUUID(), owner, "I", new Island.Area(0, 0, 32, 3, 25, 80), "classic", false, 1L);
        var before = new Island(UUID.randomUUID(), owner, "Old", new Island.Area(0, 0, 32, 3, 25, 80), "classic", false, 0L);
        var changed = new SkyEvents.Changed(before, island, SkyEvents.Changed.Kind.CREATE, owner);
        assertEquals(owner, changed.actor());
        assertEquals(before, changed.before());
        assertEquals(island.region(), island.region());

        var op = new SkyEvents.Operation("spend", owner, island, CurrencyId.COINS, 100L, "test");
        op.cancel("blocked");
        assertTrue(op.isCancelled());
        assertEquals("blocked", op.cancelReason());
        assertThrows(IllegalArgumentException.class,
                () -> new SkyEvents.Operation("spend", owner, island, CurrencyId.COINS, -1L, "bad"));
        assertThrows(IllegalArgumentException.class,
                () -> new IslandQuestBridge.Scope(island.id(), owner, Set.of(owner), -1L));
    }
}

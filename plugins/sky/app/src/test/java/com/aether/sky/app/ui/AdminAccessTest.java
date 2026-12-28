package com.aether.sky.app.ui;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class AdminAccessTest {
    @Test void administratorCannotOverrideRecoveryOrRetentionStateUsingMetadata() {
        for (String key : List.of("dimensions", "rollback", "purge.protected", "primary", "bad/key", "x".repeat(129))) {
            assertFalse(AdminAccess.editableMeta(key), key);
        }
        assertTrue(AdminAccess.editableMeta("example:notes"));
        assertEquals(Value.ALLOW, AdminAccess.state("ALLOW"));
        assertEquals(Value.DENY, AdminAccess.state("off"));
        assertEquals(Value.INHERIT, AdminAccess.state("inherit"));
        assertThrows(SkyProblem.class, () -> AdminAccess.state("unset-all"));
    }

    @Test void maximumCannotShrinkOwnedLandOrOverlapANeighbour() {
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "A",
                new Island.Area(1, 2, 32, 5, 25, 80), "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 1, "sky", 0);
        assertThrows(SkyProblem.class, () -> AdminIslands.maximum(data, 3));
        assertThrows(SkyProblem.class, () -> AdminIslands.maximum(data, 33));
        AdminIslands.maximum(data, 11);
        assertEquals(11, data.area().maxSizeChunks());
        assertEquals(5, data.area().sizeChunks());
    }

    @Test void coopCompletionSeparatesPolicyFromOneOffGrants() {
        assertTrue(CommandSuggestions.coopOptions(new String[]{"policy", ""}).contains("notify"));
        assertTrue(CommandSuggestions.coopOptions(new String[]{"policy", "team", ""}).contains("default"));
        assertTrue(CommandSuggestions.coopOptions(new String[]{"Alex", ""}).contains("+30m"));
        assertTrue(CommandSuggestions.coopOptions(new String[]{"Alex", "30m", ""}).contains("true"));
    }
}

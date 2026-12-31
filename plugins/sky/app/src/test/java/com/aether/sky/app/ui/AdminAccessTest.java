package com.aether.sky.app.ui;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig.CoopPolicy;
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
        for (String option : CoopPolicy.OPTIONS) assertFalse(AdminAccess.editableMeta(CoopPolicy.metadataKey(option)));
        for (Value state : Value.values()) assertEquals(state, AdminAccess.state(state.name()));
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

    @Test void coopPolicySuggestionsAreAcceptedAndResolveAgainstTheSameKeys() {
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "A",
                new Island.Area(1, 2, 32, 5, 25, 80), "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 1, "sky", 0);
        var policy = new CoopPolicy(false, false, false);
        var options = CommandSuggestions.coopOptions(new String[]{"policy", ""});
        for (var value : CommandSuggestions.coopOptions(new String[]{"policy", "owner", ""})) {
            for (var key : options) CoopGrants.policy(data, key, value);
            var expected = value.equals("on");
            assertEquals(new CoopPolicy(expected, expected, expected), policy.resolve(data.meta()));
        }
        assertTrue(data.meta().isEmpty());
        assertThrows(SkyProblem.class, () -> CoopGrants.policy(data, "primary", "on"));
        assertThrows(SkyProblem.class, () -> CoopGrants.policy(data, "owner", "true"));
    }

    @Test void coopCompletionSeparatesPolicyFromOneOffGrants() {
        assertTrue(CommandSuggestions.coopOptions(new String[]{"policy", ""}).contains("notify"));
        assertTrue(CommandSuggestions.coopOptions(new String[]{"policy", "team", ""}).contains("default"));
        assertTrue(CommandSuggestions.coopOptions(new String[]{"Alex", ""}).contains("+30m"));
        assertTrue(CommandSuggestions.coopOptions(new String[]{"Alex", "30m", ""}).contains("true"));
    }
}

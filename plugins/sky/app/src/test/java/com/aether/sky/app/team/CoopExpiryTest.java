package com.aether.sky.app.team;

import com.aether.sky.api.Island;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class CoopExpiryTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID member = UUID.randomUUID();
    private final IslandData island = new IslandData(new Island(UUID.randomUUID(), owner, "test",
            new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1), IslandStatus.ACTIVE, 0, "test", 0);
    private final Map<UUID, Long> online = new HashMap<>();

    private UUID add(boolean logout, boolean ownerOffline, boolean allOffline, long expires) {
        UUID actor = UUID.randomUUID();
        island.coops().put(actor, new IslandData.Coop(expires, logout, "coop", owner, 100, ownerOffline, allOffline));
        return actor;
    }

    private Map<UUID, IslandData.Coop> stale() {
        var predicate = CoopExpiry.stale(island, 200, id -> online.getOrDefault(id, CoopExpiry.OFFLINE));
        return CoopExpiry.matching(island, predicate);
    }

    @Test void aReconnectDuringAnExclusiveMutationDoesNotExtendThePreviousSession() {
        var collaborator = add(true, false, false, Long.MAX_VALUE);
        online.put(collaborator, 90L);
        assertTrue(stale().isEmpty());
        online.put(collaborator, 150L);
        var expired = stale();
        assertEquals(Set.of(collaborator), expired.keySet());
        island.coops().put(collaborator, new IslandData.Coop(Long.MAX_VALUE, true, "coop", owner, 170, false, false));
        assertTrue(stale().isEmpty());
        assertTrue(CoopExpiry.matching(island, (id, grant) -> grant.equals(expired.get(id))).isEmpty());
        online.clear();
        assertEquals(Set.of(collaborator), stale().keySet());
    }

    @Test void ownerAndAllMemberConditionsAreIndependentOfExpiryAndPermanence() {
        island.members().put(owner, new IslandData.Member("owner", TriStateBitSet.EMPTY));
        island.members().put(member, new IslandData.Member("member", TriStateBitSet.EMPTY));
        var ownerOnly = add(false, true, false, Long.MAX_VALUE);
        var team = add(false, false, true, Long.MAX_VALUE);
        var timed = add(false, false, false, 200);
        add(false, false, false, Long.MAX_VALUE);
        online.put(owner, 50L);
        online.put(member, 50L);
        assertEquals(Set.of(timed), stale().keySet());
        online.remove(owner);
        assertEquals(Set.of(timed, ownerOnly), stale().keySet());
        online.clear();
        assertEquals(Set.of(timed, ownerOnly, team), stale().keySet());
    }

    @Test void longMutationsDoNotExhaustRevocationRetries() {
        assertEquals(1_000, CoopExpiry.retryDelay(0));
        assertEquals(16_000, CoopExpiry.retryDelay(4));
        assertEquals(60_000, CoopExpiry.retryDelay(5));
        assertEquals(60_000, CoopExpiry.retryDelay(Integer.MAX_VALUE));
    }
}

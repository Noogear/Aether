package com.aether.sky.app.team;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.permission.PermissionFixture;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class IslandInvitationsTest {
    private final UUID target = UUID.randomUUID();
    private final UUID sender = UUID.randomUUID();
    private final UUID island = UUID.randomUUID();
    private final List<Runnable> tasks = new ArrayList<>();
    private final List<UUID> refreshes = new ArrayList<>();
    private final IslandInvitations invitations = new IslandInvitations((delay, task) -> {
        tasks.add(task);
        return () -> tasks.remove(task);
    }, PermissionFixture.create(), (id, player) -> {
        assertEquals(target, player);
        refreshes.add(id);
    });

    @Test void reinvitingRetiresTheOldTimerAndItsLateCallbackCannotRevokeANewerOffer() {
        invitations.send(target, sender, island, 30_000);
        var stale = tasks.getFirst();
        invitations.send(target, sender, island, 60_000);
        assertEquals(1, tasks.size());
        stale.run();
        assertEquals(List.of(island), invitations.inbox(target));
        assertTrue(refreshes.isEmpty());
        invitations.decline(island, target);
        assertTrue(tasks.isEmpty());
        assertFalse(invitations.hasInvitation(island, target));
        assertEquals(List.of(island), refreshes);
        assertThrows(SkyProblem.class, () -> invitations.decline(island, target));
    }

    @Test void joiningAnotherIslandInvalidatesAllOutstandingVisitorAccess() {
        var other = UUID.randomUUID();
        invitations.send(target, sender, island, 30_000);
        invitations.send(target, sender, other, 60_000);
        invitations.clearInbox(target);
        assertTrue(tasks.isEmpty());
        assertTrue(invitations.inbox(target).isEmpty());
        assertEquals(2, refreshes.size());
        assertTrue(refreshes.containsAll(List.of(island, other)));
    }

    @Test void bansAndIslandDeletionCancelOnlyMatchingInvitations() {
        var other = UUID.randomUUID();
        invitations.send(target, sender, island, 30_000);
        invitations.send(target, sender, other, 60_000);
        invitations.clearInvitationsForIsland(island);
        assertEquals(1, tasks.size());
        assertEquals(List.of(other), invitations.inbox(target));
        invitations.revoke(other, target);
        assertTrue(tasks.isEmpty());
        assertTrue(invitations.inbox(target).isEmpty());
    }
}

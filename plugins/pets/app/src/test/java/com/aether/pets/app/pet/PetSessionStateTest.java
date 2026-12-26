package com.aether.pets.app.pet;

import com.aether.gameplay.common.CooldownStore;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;

import static org.bukkit.event.player.PlayerRespawnEvent.RespawnReason.*;
import static org.junit.jupiter.api.Assertions.*;

final class PetSessionStateTest {
    private final PetSessionState state = new PetSessionState(UUID.randomUUID());

    @Test
    void crossWorldDeathAndPluginRespawnWaitForTheMatchingPostEvent() {
        for (var reason : List.of(RespawnReason.DEATH, RespawnReason.PLUGIN)) {
            state.respawn.set(reason);
            assertSame(reason, state.onWorldSwitch());
            assertFalse(state.respawn.compareAndSet(END_PORTAL, null));
            assertTrue(state.respawn.compareAndSet(reason, null));
            assertFalse(state.respawn.compareAndSet(reason, null));
            assertNull(state.onWorldSwitch());
        }
    }

    @Test
    void endReturnCompletesOnWorldChangeWithOrWithoutALaterPostEvent() {
        state.respawn.set(END_PORTAL);
        assertSame(END_PORTAL, state.onWorldSwitch());
        assertFalse(state.respawn.compareAndSet(END_PORTAL, null));
        assertNull(state.onWorldSwitch());
        state.respawn.set(END_PORTAL);
        assertTrue(state.respawn.compareAndSet(END_PORTAL, null));
        assertNull(state.onWorldSwitch());
    }

    @Test
    void disconnectDiscardsAnUnfinishedRespawn() {
        state.respawn.set(DEATH);
        PetSessionState.detachState(state, new CooldownStore(64));
        assertFalse(state.respawn.compareAndSet(DEATH, null));
        assertNull(state.onWorldSwitch());
    }

    @Test
    void cancelledOrRedirectedPortalCannotRandomizeOnAnUnrelatedWorldSwitch() {
        Player player = stub(Player.class);
        World from = stub(World.class);
        World to = stub(World.class);
        var event = new PlayerTeleportEvent(player, new Location(from, 0, 64, 0), new Location(to, 0, 64, 0));
        state.respawn.set(END_PORTAL);
        state.onTeleport(event);
        assertEquals(END_PORTAL, state.respawn.get());
        event.setCancelled(true);
        state.onTeleport(event);
        assertNull(state.onWorldSwitch());
        state.respawn.set(END_PORTAL);
        event.setCancelled(false);
        event.setTo(event.getFrom());
        state.onTeleport(event);
        assertNull(state.onWorldSwitch());
        state.respawn.set(DEATH);
        state.onTeleport(event);
        assertSame(DEATH, state.onWorldSwitch());
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> { throw new AssertionError(method); }));
    }

}

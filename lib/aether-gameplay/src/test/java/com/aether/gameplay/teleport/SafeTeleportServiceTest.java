package com.aether.gameplay.teleport;

import com.aether.engine.session.SessionRegistry;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SafeTeleportServiceTest {
    @Test
    void unsafeFloorClassifierRejectsPermeableHazardsAndAcceptsSolidShapes() {
        assertTrue(SafeTeleportService.isUnsafeFloorName("OAK_FENCE"));
        assertTrue(SafeTeleportService.isUnsafeFloorName("COBBLESTONE_WALL"));
        assertTrue(SafeTeleportService.isUnsafeFloorName("GLASS_PANE"));
        assertTrue(SafeTeleportService.isUnsafeFloorName("WHITE_CARPET"));
        assertTrue(SafeTeleportService.isUnsafeFloorName("IRON_BARS"));
        assertTrue(SafeTeleportService.isUnsafeFloorName("SCAFFOLDING"));
        assertFalse(SafeTeleportService.isUnsafeFloorName("STONE_SLAB"));
        assertFalse(SafeTeleportService.isUnsafeFloorName("OAK_STAIRS"));
        assertFalse(SafeTeleportService.isUnsafeFloorName("GLASS"));
        assertFalse(SafeTeleportService.isUnsafeFloorName("STONE"));
    }

    @Test
    void optionsValidateBoundsAndExposeImmediatePreset() {
        assertEquals(0, SafeTeleportService.Options.IMMEDIATE.warmupTicks());
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(-1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(0, -1, false));
        assertEquals(5, SafeTeleportService.Result.Reason.values().length);
        var failed = new SafeTeleportService.Result.Failed(SafeTeleportService.Result.Reason.NO_SAFE_SPOT, "void");
        assertFalse(failed.succeeded());
    }

    @Test
    void protectFallResetsPlayerFallDistance() {
        AtomicReference<Float> fall = new AtomicReference<>(18.5F);
        UUID id = UUID.randomUUID();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setFallDistance" -> {
                        fall.set((Float) args[0]);
                        yield null;
                    }
                    case "getUniqueId" -> id;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        SessionRegistry sessions = SessionRegistry.forStandalone();
        var stateKey = SafeTeleportService.registerStateKey(sessions, s -> {});
        SafeTeleportService.markFallProtected(player, sessions, stateKey);
        assertEquals(0.0F, fall.get());
        sessions.keys().unregister(stateKey);
    }
}

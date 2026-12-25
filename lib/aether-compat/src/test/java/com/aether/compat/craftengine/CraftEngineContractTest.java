package com.aether.compat.craftengine;

import com.aether.engine.item.CustomBlockProvider;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionProvider;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.ProviderDecision;
import net.kyori.adventure.text.Component;
import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;
import net.momirealms.craftengine.libraries.antigrieflib.Flag;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for CraftEngine bridges: explicit action taxonomy, pre-check isolation,
 * detachable {@link AetherAntiGriefAdapter}, item key validation, reload flag forwarding,
 * and {@link CustomBlockProvider} option semantics.
 */
final class CraftEngineContractTest {

    @Test
    void craftEngineActionsDistinguishPreChecksFromCommittedMutations() {
        assertEquals(9, CraftEngineAction.values().length);
        assertTrue(CraftEngineAction.BLOCK_ATTEMPT_PLACE.isPreCheck());
        assertTrue(CraftEngineAction.FURNITURE_ATTEMPT_PLACE.isPreCheck());
        assertTrue(CraftEngineAction.FURNITURE_HIT.isPreCheck());

        assertFalse(CraftEngineAction.BLOCK_PLACE.isPreCheck());
        assertFalse(CraftEngineAction.BLOCK_BREAK.isPreCheck());
        assertFalse(CraftEngineAction.BLOCK_INTERACT.isPreCheck());
        assertFalse(CraftEngineAction.FURNITURE_PLACE.isPreCheck());
        assertFalse(CraftEngineAction.FURNITURE_BREAK.isPreCheck());
        assertFalse(CraftEngineAction.FURNITURE_INTERACT.isPreCheck());

        assertEquals(ProtectionAction.CUSTOM_BLOCK_PLACE, CraftEngineAction.BLOCK_ATTEMPT_PLACE.protectionAction());
        assertEquals(ProtectionAction.CUSTOM_BLOCK_PLACE, CraftEngineAction.BLOCK_PLACE.protectionAction());
        assertEquals(ProtectionAction.CUSTOM_BLOCK_BREAK, CraftEngineAction.BLOCK_BREAK.protectionAction());
        assertEquals(ProtectionAction.CUSTOM_BLOCK_INTERACT, CraftEngineAction.BLOCK_INTERACT.protectionAction());
        assertEquals(ProtectionAction.FURNITURE_PLACE, CraftEngineAction.FURNITURE_ATTEMPT_PLACE.protectionAction());
        assertEquals(ProtectionAction.FURNITURE_PLACE, CraftEngineAction.FURNITURE_PLACE.protectionAction());
        assertEquals(ProtectionAction.FURNITURE_BREAK, CraftEngineAction.FURNITURE_HIT.protectionAction());
        assertEquals(ProtectionAction.FURNITURE_BREAK, CraftEngineAction.FURNITURE_BREAK.protectionAction());
        assertEquals(ProtectionAction.FURNITURE_INTERACT, CraftEngineAction.FURNITURE_INTERACT.protectionAction());
    }

    @Test
    void guardBridgeIsolatesPreChecksRespectsManagedBlocksAndAntiGriefAdapterDetachesCleanly() {
        Plugin host = proxy(Plugin.class, (m, a) -> null);
        World world = stubWorld(UUID.randomUUID(), "sky");
        UUID playerId = UUID.randomUUID();
        List<Component> actionBars = new ArrayList<>();
        Location loc = new Location(world, 4, 64, 8);
        Player player = stubPlayer(playerId, loc, actionBars);
        Entity entity = stubEntity(loc);

        AtomicReference<ProviderDecision> decision = new AtomicReference<>(ProviderDecision.ALLOW);
        AtomicInteger committed = new AtomicInteger();
        AtomicBoolean managedProtected = new AtomicBoolean(false);
        ManagedBreakChecker checker = (p, l) -> !managedProtected.get();

        try (ProtectionService protection = new ProtectionService(false, Duration.ofSeconds(5), 64)) {
            protection.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "sky"; }
                @Override public ProviderDecision evaluate(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    return decision.get();
                }
                @Override public @Nullable Component denyReason(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    return Component.text("Protected");
                }
                @Override public void onCommittedAction(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    committed.incrementAndGet();
                }
            });

            CraftEngineGuardBridge guard = new CraftEngineGuardBridge(protection, checker);
            // Pre-check actions never trigger onCommittedAction
            assertTrue(guard.evaluate(player, loc, CraftEngineAction.BLOCK_ATTEMPT_PLACE));
            assertTrue(guard.evaluate(player, loc, CraftEngineAction.FURNITURE_ATTEMPT_PLACE));
            assertTrue(guard.evaluate(player, loc, CraftEngineAction.FURNITURE_HIT));
            assertEquals(0, committed.get());

            // Committed actions trigger onCommittedAction once each
            assertTrue(guard.evaluate(player, loc, CraftEngineAction.BLOCK_PLACE));
            assertTrue(guard.evaluate(player, loc, CraftEngineAction.FURNITURE_BREAK));
            assertEquals(2, committed.get());

            // Denial cancels and emits action bar without triggering onCommittedAction
            decision.set(ProviderDecision.DENY);
            assertFalse(guard.evaluate(player, loc, CraftEngineAction.BLOCK_BREAK));
            assertEquals(2, committed.get());
            assertEquals(1, actionBars.size());

            // Managed block protects BLOCK_BREAK even when ProtectionService allows
            decision.set(ProviderDecision.ALLOW);
            managedProtected.set(true);
            assertFalse(guard.evaluate(player, loc, CraftEngineAction.BLOCK_BREAK));
            assertEquals(2, committed.get());

            // Production AetherAntiGriefAdapter honors ManagedBreakChecker, ProtectionService, never commits, and detaches
            AetherAntiGriefAdapter liveAdapter = new AetherAntiGriefAdapter(host, protection, checker);
            assertEquals("AetherLib", liveAdapter.id());
            assertTrue(liveAdapter.test(player, Flag.PLACE, loc));
            assertFalse(liveAdapter.test(player, Flag.BREAK, loc));
            assertEquals(2, committed.get());
            decision.set(ProviderDecision.DENY);
            assertFalse(liveAdapter.test(player, Flag.PLACE, loc));
            liveAdapter.detach();
            assertTrue(liveAdapter.test(player, Flag.PLACE, loc));

            // Recording delegate verifies all 9 AntiGriefLib Flag mappings + unknown pass-through
            decision.set(ProviderDecision.ALLOW);
            List<ProtectionAction> seenActions = new ArrayList<>();
            AetherAntiGriefAdapter mappingAdapter = new AetherAntiGriefAdapter(host, (p, l, action) -> {
                seenActions.add(action);
                return action != ProtectionAction.CUSTOM_BLOCK_BREAK || checker.allowBreak(p, l);
            });
            assertTrue(mappingAdapter.test(player, Flag.PLACE, loc));
            assertFalse(mappingAdapter.test(player, Flag.BREAK, loc));
            assertTrue(mappingAdapter.test(player, Flag.OPEN_CONTAINER, loc));
            assertTrue(mappingAdapter.test(player, Flag.INTERACT, loc));
            assertTrue(mappingAdapter.test(player, Flag.OPEN_DOOR, loc));
            assertTrue(mappingAdapter.test(player, Flag.USE_BUTTON, loc));
            assertTrue(mappingAdapter.test(player, Flag.USE_PRESSURE_PLATE, loc));
            assertTrue(mappingAdapter.test(player, Flag.INTERACT_ENTITY, entity));
            assertTrue(mappingAdapter.test(player, Flag.DAMAGE_ENTITY, entity));
            assertTrue(mappingAdapter.test(player, Flag.of(String.class, "unknown_flag"), "val"));
            assertEquals(List.of(
                    ProtectionAction.CUSTOM_BLOCK_PLACE,
                    ProtectionAction.CUSTOM_BLOCK_BREAK,
                    ProtectionAction.OPEN_CONTAINER,
                    ProtectionAction.INTERACT,
                    ProtectionAction.INTERACT,
                    ProtectionAction.INTERACT,
                    ProtectionAction.INTERACT,
                    ProtectionAction.FURNITURE_INTERACT,
                    ProtectionAction.FURNITURE_BREAK
            ), seenActions);
            mappingAdapter.detach();
            assertTrue(mappingAdapter.test(player, Flag.BREAK, loc));
            assertEquals(9, seenActions.size());
        }
    }

    @Test
    void itemIdValidationReloadFlagAndBlockOptionSemanticsHold() {
        assertTrue(CraftEngineItemBridge.isValidItemId("aether:ruby"));
        assertTrue(CraftEngineItemBridge.isValidItemId("ruby"));
        assertTrue(CraftEngineItemBridge.isValidItemId("my_ns:item/sub"));
        assertFalse(CraftEngineItemBridge.isValidItemId(null));
        assertFalse(CraftEngineItemBridge.isValidItemId(""));
        assertFalse(CraftEngineItemBridge.isValidItemId("   "));
        assertFalse(CraftEngineItemBridge.isValidItemId("BadCase"));
        assertFalse(CraftEngineItemBridge.isValidItemId("bad space:item"));
        assertFalse(CraftEngineItemBridge.isValidItemId("a:b:c"));

        List<Boolean> reloadFlags = new ArrayList<>();
        CraftEngineReloadBridge reloadBridge = new CraftEngineReloadBridge(reloadFlags::add);
        reloadBridge.onCraftEngineReload(new CraftEngineReloadEvent(null));
        reloadBridge.onCraftEngineReload(new CraftEngineReloadEvent(null));
        assertEquals(List.of(true, false), reloadFlags);

        assertEquals(3, CustomBlockProvider.PlaceOptions.DEFAULT.updateFlags());
        assertTrue(CustomBlockProvider.PlaceOptions.DEFAULT.playSound());
        assertFalse(CustomBlockProvider.PlaceOptions.DEFAULT.checkCanSurvive());
        assertFalse(CustomBlockProvider.RemoveOptions.PLAYER_BREAK.movedByPiston());
        assertTrue(CustomBlockProvider.RemoveOptions.PLAYER_BREAK.dropLoot());
        assertTrue(CustomBlockProvider.RemoveOptions.PLAYER_BREAK.sendLevelEvent());
        assertTrue(CustomBlockProvider.RemoveOptions.PISTON.movedByPiston());
        assertFalse(CustomBlockProvider.RemoveOptions.PISTON.dropLoot());
        assertFalse(CustomBlockProvider.RemoveOptions.SILENT.sendLevelEvent());
    }

    @FunctionalInterface
    private interface ProxyDispatch {
        @Nullable Object invoke(String method, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, ProxyDispatch dispatch) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> switch (m.getName()) {
            case "equals" -> p == a[0];
            case "hashCode" -> System.identityHashCode(p);
            case "toString" -> iface.getSimpleName() + "Stub";
            default -> dispatch.invoke(m.getName(), a == null ? new Object[0] : a);
        });
    }

    private static World stubWorld(UUID id, String name) {
        return proxy(World.class, (m, a) -> switch (m) {
            case "getUID" -> id;
            case "getName" -> name;
            default -> null;
        });
    }

    private static Entity stubEntity(Location loc) {
        return proxy(Entity.class, (m, a) -> "getLocation".equals(m) ? loc : null);
    }

    private static Player stubPlayer(UUID id, Location loc, List<Component> actionBars) {
        return proxy(Player.class, (m, a) -> switch (m) {
            case "getUniqueId" -> id;
            case "getLocation" -> loc;
            case "sendActionBar" -> {
                if (a.length > 0 && a[0] instanceof Component c) actionBars.add(c);
                yield null;
            }
            default -> null;
        });
    }
}

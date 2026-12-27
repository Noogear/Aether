package com.aether.gameplay.player;

import com.aether.engine.session.SessionRegistry;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerHideEntityEvent;
import org.bukkit.event.player.PlayerShowEntityEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link PlayerVisibilityService} lock-free vanish/spectator/canSee snapshots,
 * reverse-indexed O(k) quit cleanup, join-time vanished reconciliation, change callbacks,
 * and {@code viewerFilterForOwner} predicates.
 */
final class PlayerVisibilityServiceTest {

    @Test
    void visibleNamesAndPlayersShareViewerFilteringAndSkipUnboundSessions() {
        UUID id = UUID.randomUUID(), other = UUID.randomUUID();
        Player viewer = stubPlayer(id, new AtomicBoolean(), new AtomicBoolean(), new AtomicReference<>(GameMode.SURVIVAL), Set.of());
        Player target = stubPlayer(other, new AtomicBoolean(), new AtomicBoolean(), new AtomicReference<>(GameMode.SURVIVAL), Set.of());
        try (var sessions = SessionRegistry.forStandalone();
             var service = new PlayerVisibilityService(null, sessions)) {
            sessions.attachSynthetic(UUID.randomUUID(), null);
            sessions.attachPlayer(viewer);
            sessions.attachPlayer(target);
            assertEquals(2, service.visiblePlayers(viewer).count());
            service.recordHidden(id, other);
            assertEquals(List.of(id.toString()), service.visibleNames(viewer));
            var console = (CommandSender) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{CommandSender.class},
                    (proxy, method, args) -> { throw new AssertionError(method); });
            assertEquals(Set.of(id.toString(), other.toString()), Set.copyOf(service.visibleNames(console)));
            assertEquals(target, sessions.onlinePlayer(other));
            sessions.detachPlayer(other);
            assertNull(sessions.onlinePlayer(other));
            assertEquals(List.of(id.toString()), service.visibleNames(viewer));
        }
    }

    @Test
    void visibilityServiceTracksVanishSpectatorPerViewerHideReverseCleanupAndSceneFilters() {
        UUID ownerId = UUID.randomUUID();
        UUID normalViewerId = UUID.randomUUID();
        UUID staffViewerId = UUID.randomUUID();

        AtomicBoolean ownerVanishedMeta = new AtomicBoolean(false);
        AtomicBoolean ownerInvisible = new AtomicBoolean(false);
        AtomicReference<GameMode> ownerMode = new AtomicReference<>(GameMode.SURVIVAL);
        Player owner = stubPlayer(ownerId, ownerVanishedMeta, ownerInvisible, ownerMode, Set.of());
        Player normalViewer = stubPlayer(normalViewerId, new AtomicBoolean(false), new AtomicBoolean(false), new AtomicReference<>(GameMode.SURVIVAL), Set.of(ownerId));
        Player staffViewer = stubPlayer(staffViewerId, new AtomicBoolean(false), new AtomicBoolean(false), new AtomicReference<>(GameMode.SURVIVAL), Set.of());

        List<UUID> notifications = new ArrayList<>();

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (PlayerVisibilityService service = new PlayerVisibilityService(null, sessions)) {
            PlayerVisibilityListener listener = new PlayerVisibilityListener(service);
            var reg = service.onVisibilityChanged(notifications::add);

            // Default state: publicly visible and everyone sees everyone
            assertTrue(service.isPubliclyVisibleAsync(ownerId));
            assertTrue(service.canSeeAsync(normalViewerId, ownerId));
            assertTrue(service.canSeeAsync(ownerId, ownerId));

            // 1. Owner enters vanish and Bukkit fires PlayerHideEntityEvent for normalViewer (but NOT staffViewer)
            ownerVanishedMeta.set(true);
            listener.onHideEntity(new PlayerHideEntityEvent(normalViewer, owner));
            assertTrue(service.isVanishedAsync(ownerId));
            assertFalse(service.isPubliclyVisibleAsync(ownerId));
            assertFalse(service.canSeeAsync(normalViewerId, ownerId));
            assertTrue(service.canSeeAsync(staffViewerId, ownerId));
            assertTrue(service.canSeeAsync(ownerId, ownerId));
            assertFalse(notifications.isEmpty());

            // 2. viewerFilterForOwner: per-viewer mode hides from normalViewer, keeps staffViewer & owner
            Predicate<Player> perViewerFilter = service.viewerFilterForOwner(ownerId, false, true);
            assertFalse(perViewerFilter.test(normalViewer));
            assertTrue(perViewerFilter.test(staffViewer));
            assertTrue(perViewerFilter.test(owner));

            // Global vanish hide mode hides from everyone while owner is vanished
            Predicate<Player> globalVanishFilter = service.viewerFilterForOwner(ownerId, true, true);
            assertFalse(globalVanishFilter.test(normalViewer));
            assertFalse(globalVanishFilter.test(staffViewer));
            assertFalse(globalVanishFilter.test(owner));

            // 3. New player joining while owner is already vanished gets auto-reconciled against vanishedPlayers
            UUID lateJoinerId = UUID.randomUUID();
            Player lateJoiner = stubPlayer(lateJoinerId, new AtomicBoolean(false), new AtomicBoolean(false), new AtomicReference<>(GameMode.SURVIVAL), Set.of(ownerId));
            sessions.attachPlayer(lateJoiner);
            assertFalse(service.canSeeAsync(lateJoinerId, ownerId));

            // 4. Owner leaves vanish -> PlayerShowEntityEvent restores visibility and clears vanished flag
            ownerVanishedMeta.set(false);
            listener.onShowEntity(new PlayerShowEntityEvent(normalViewer, owner));
            assertFalse(service.isVanishedAsync(ownerId));
            assertTrue(service.canSeeAsync(normalViewerId, ownerId));
            assertTrue(globalVanishFilter.test(normalViewer));

            // 5. Spectator transition hides from everyone regardless of vanish
            ownerMode.set(GameMode.SPECTATOR);
            listener.onGameModeChange(new PlayerGameModeChangeEvent(
                    owner, GameMode.SPECTATOR, PlayerGameModeChangeEvent.Cause.COMMAND, null
            ));
            assertTrue(service.isSpectatorAsync(ownerId));
            assertFalse(perViewerFilter.test(owner));
            assertFalse(perViewerFilter.test(staffViewer));

            // 5.5 Potion INVISIBILITY hides only when hideWhenInvisible is enabled (both syncFromEntityThread & setInvisible)
            Predicate<Player> invisAwareFilter = service.viewerFilterForOwner(ownerId, false, false, true);
            assertTrue(invisAwareFilter.test(owner));
            ownerInvisible.set(true);
            service.syncFromEntityThread(owner);
            assertTrue(service.isInvisibleAsync(ownerId));
            assertFalse(invisAwareFilter.test(owner));
            assertFalse(invisAwareFilter.test(staffViewer));
            ownerInvisible.set(false);
            service.setInvisible(ownerId, false);
            assertFalse(service.isInvisibleAsync(ownerId));
            assertTrue(invisAwareFilter.test(owner));

            // 6. Reverse-indexed quit cleanup removes owner from lateJoiner's hiddenTargets in O(k)
            sessions.detachPlayer(ownerId);
            assertFalse(service.isVanishedAsync(ownerId));
            assertFalse(service.isSpectatorAsync(ownerId));
            assertTrue(service.canSeeAsync(lateJoinerId, ownerId));

            // 7. After all hides clear, activeHiddenPairs fast-path reports full visibility
            sessions.detachPlayer(normalViewerId);
            assertTrue(service.canSeeAsync(normalViewerId, staffViewerId));

            int beforeUnreg = notifications.size();
            reg.close();
            service.setVanished(staffViewerId, true);
            assertEquals(beforeUnreg, notifications.size());
        }
    }

    @SuppressWarnings("deprecation")
    private static Player stubPlayer(
            UUID uid, AtomicBoolean vanishedMeta, AtomicBoolean invisibleFlag, AtomicReference<GameMode> mode, Set<UUID> hiddenTargetIds
    ) {
        var mv = Proxy.newProxyInstance(
                org.bukkit.metadata.MetadataValue.class.getClassLoader(),
                new Class<?>[]{org.bukkit.metadata.MetadataValue.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "asBoolean" -> vanishedMeta.get();
                    case "value" -> vanishedMeta.get();
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> uid.toString();
                    case "isOnline" -> true;
                    case "isInvisible" -> invisibleFlag.get();
                    case "getGameMode" -> mode.get();
                    case "hasMetadata" -> "vanished".equals(args[0]) && vanishedMeta.get();
                    case "getMetadata" -> "vanished".equals(args[0]) && vanishedMeta.get() ? List.of(mv) : List.of();
                    case "canSee" -> !(args[0] instanceof Player p) || !hiddenTargetIds.contains(p.getUniqueId());
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}

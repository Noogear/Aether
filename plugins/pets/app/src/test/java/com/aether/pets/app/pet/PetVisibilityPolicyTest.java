package com.aether.pets.app.pet;

import com.aether.engine.session.SessionRegistry;
import com.aether.core.config.YamlLoader;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.AetherPetsPlugin;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsCoreConfig;
import com.aether.pets.app.config.PetsRuntimeConfig;
import org.bukkit.GameMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PetVisibilityPolicyTest {

    @Test
    void visibilityPolicyHandlesHeadMountHideOthersCombatCooldownAndGameModes(@TempDir Path tempDir) {
        PetsConfig baseCfg = PetsConfig.codec(tempDir).decodeOrThrow(
                YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/config.yml"))
        );
        PetsConfig cfg = withVisibilityOverrides(baseCfg, true, true, Set.of(GameMode.SPECTATOR, GameMode.CREATIVE));

        try (var sessions = SessionRegistry.forStandalone();
             var visibility = new PlayerVisibilityService(null, sessions)) {
            checkVisibility(cfg, visibility, sessions);
        }
    }

    private static void checkVisibility(PetsConfig cfg, PlayerVisibilityService visibility, SessionRegistry sessions) {
        CooldownStore cooldowns = new CooldownStore(64);
        var key = sessions.keys().register("pets:test", _ -> new PetSessionState(), PetSessionState::detach, false);
        PetVisibilityPolicy policy = new PetVisibilityPolicy(visibility, sessions, key);
        UUID owner = UUID.randomUUID();
        var state = sessions.attachSynthetic(owner, null).getOrCreate(key);
        UUID viewer = UUID.randomUUID();

        // Chunk packets may arrive before login preferences are available.
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        policy.setHideOthers(viewer, false);

        // Live HEAD_MOUNT owner visibility toggles immediately with PetMode
        assertTrue(policy.canSee(owner, state, owner, PetMode.COMFORT_HOVER, cfg));
        assertFalse(policy.canSee(owner, state, owner, PetMode.HEAD_MOUNT, cfg));
        assertTrue(policy.canSee(owner, state, viewer, PetMode.HEAD_MOUNT, cfg));

        // hideOthers only suppresses non-owners
        policy.setHideOthers(viewer, true);
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        assertTrue(policy.canSee(owner, state, owner, PetMode.COMFORT_HOVER, cfg));
        policy.setHideOthers(viewer, false);
        assertTrue(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));

        // Non-spectator hidden gamemode (CREATIVE) hides pet until leaving it
        policy.updateGameMode(owner, GameMode.CREATIVE);
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        policy.updateGameMode(owner, GameMode.SURVIVAL);
        assertTrue(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));

        // PlayerVisibilityService vanish, invisibility, spectator, and per-viewer hide
        visibility.setVanished(owner, true);
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        visibility.setVanished(owner, false);
        visibility.setInvisible(owner, true);
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        visibility.setInvisible(owner, false);
        visibility.setSpectator(owner, true);
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        visibility.setSpectator(owner, false);
        visibility.recordHidden(viewer, owner);
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        assertTrue(policy.canSee(owner, state, owner, PetMode.COMFORT_HOVER, cfg));
        visibility.recordShown(viewer, owner);
        assertTrue(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));

        var shared = cooldowns.timer("other_plugin:skill");
        assertTrue(shared.tryAcquire(owner, Duration.ofSeconds(30).toNanos()));
        state.combat.set(Duration.ofSeconds(10).toNanos());
        assertTrue(state.combat.active());
        assertFalse(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
        var hidden = new java.util.concurrent.atomic.AtomicBoolean(true);
        state.combat.set(Duration.ofSeconds(20).toNanos());
        assertFalse(state.endCombat(hidden));
        assertTrue(hidden.get());
        state.combat.set(0);
        assertTrue(state.endCombat(hidden));
        assertFalse(state.endCombat(hidden));
        assertFalse(hidden.get());
        state.combat.set(Duration.ofSeconds(10).toNanos());
        assertTrue(state.debounce.tryAcquire(Duration.ofSeconds(1).toNanos()));
        sessions.detachPlayer(owner);
        state = sessions.attachSynthetic(owner, null).getOrCreate(key);
        assertFalse(state.combat.active());
        assertFalse(state.debounce.active());
        assertTrue(shared.remainingNanos(owner) > 0L);
        assertTrue(policy.canSee(owner, state, viewer, PetMode.COMFORT_HOVER, cfg));
    }

    private static PetsConfig withVisibilityOverrides(
            PetsConfig base, boolean hideFromOwner, boolean hideInCombat, Set<GameMode> hiddenModes
    ) {
        var oldCore = base.core();
        var oldVis = oldCore.visibility();
        PetsCoreConfig nextCore = new PetsCoreConfig(
                oldCore.commands(), oldCore.menus(), oldCore.settings(),
                new PetsCoreConfig.VisibilityConfig(
                        oldVis.hideWhenInvisible(), oldVis.hideWhenVanished(),
                        hideInCombat, oldVis.combatHideSeconds(), hiddenModes
                ),
                oldCore.nickname(), oldCore.hooks()
        );
        var oldRun = base.runtime();
        var oldHead = oldRun.headMount();
        PetsRuntimeConfig nextRun = new PetsRuntimeConfig(
                oldRun.movement(),
                new PetsRuntimeConfig.HeadMountConfig(oldHead.scaleMultiplier(), hideFromOwner),
                oldRun.performance()
        );
        return new PetsConfig(base.database(), nextCore, nextRun, base.visual());
    }
}

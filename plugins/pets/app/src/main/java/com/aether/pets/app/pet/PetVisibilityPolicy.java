package com.aether.pets.app.pet;

import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.config.PetsConfig;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Lock-free pet visibility policy combining {@link PlayerVisibilityService}, shared
 * {@link CooldownStore} combat-hide timers, per-owner {@link GameMode} snapshots,
 * viewer hide-others preferences, and live first-person {@code HEAD_MOUNT} hiding.
 */
final class PetVisibilityPolicy {

    static final String COMBAT_HIDE_KEY = "aetherpets:combat_hide";

    private final PlayerVisibilityService visibility;
    private final CooldownStore cooldowns;
    private final SessionRegistry sessions;
    private final SessionKey<PetSessionState> sessionKey;

    PetVisibilityPolicy(PlayerVisibilityService visibility, CooldownStore cooldowns) {
        this(visibility, cooldowns, SessionRegistry.forStandalone());
    }

    private PetVisibilityPolicy(PlayerVisibilityService visibility, CooldownStore cooldowns, SessionRegistry sessions) {
        this(visibility, cooldowns, sessions,
                sessions.keys().register("aetherpets:pet_session", s -> new PetSessionState(s.playerId()), null, false));
    }

    PetVisibilityPolicy(
            PlayerVisibilityService visibility, CooldownStore cooldowns,
            SessionRegistry sessions, SessionKey<PetSessionState> sessionKey
    ) {
        this.visibility = Objects.requireNonNull(visibility, "visibility");
        this.cooldowns = Objects.requireNonNull(cooldowns, "cooldowns");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.sessionKey = Objects.requireNonNull(sessionKey, "sessionKey");
    }

    void setHideOthers(UUID playerId, boolean hideOthers) {
        PetSessionState st = getOrCreate(playerId);
        if (st != null) st.showOthers = !hideOthers;
    }

    boolean isHidingOthers(UUID viewerId) {
        PetSessionState st = find(viewerId);
        return st == null || !st.showOthers;
    }

    void updateGameMode(UUID playerId, GameMode gameMode) {
        PetSessionState st = getOrCreate(playerId);
        if (st != null) st.gameMode.set(Objects.requireNonNull(gameMode, "gameMode"));
    }

    void markCombatHidden(UUID playerId, int seconds) {
        if (seconds < 0) {
            throw new IllegalArgumentException("combat hide seconds must be >= 0: " + seconds);
        }
        if (seconds > 0) {
            cooldowns.setCooldown(playerId, COMBAT_HIDE_KEY, Duration.ofSeconds(seconds));
        }
    }

    boolean isCombatHidden(UUID playerId) {
        return cooldowns.remainingNanos(playerId, COMBAT_HIDE_KEY) > 0L;
    }

    boolean endCombat(UUID playerId, AtomicBoolean hidden) {
        if (!hidden.get() || isCombatHidden(playerId)) return false;
        hidden.set(false);
        // A hit between the first read and clearing the watch must renew it.
        if (isCombatHidden(playerId)) hidden.set(true);
        return true;
    }

    void forgetPlayer(UUID playerId) {
        PetSessionState st = PetSessionState.findState(sessions, sessionKey, playerId);
        if (st != null) {
            st.showOthers = false;
            st.gameMode.set(null);
        }
        cooldowns.reset(playerId, COMBAT_HIDE_KEY);
    }

    boolean canSee(UUID ownerId, UUID viewerId, PetMode liveMode, PetsConfig cfg) {
        if (viewerId.equals(ownerId)
                && liveMode == PetMode.HEAD_MOUNT
                && cfg.runtime().headMount().hideFromOwner()) {
            return false;
        }
        if (!viewerId.equals(ownerId) && isHidingOthers(viewerId)) {
            return false;
        }
        if (isOwnerHidden(ownerId, cfg.core().visibility())) {
            return false;
        }
        return visibility.canSeeAsync(viewerId, ownerId);
    }

    private boolean isOwnerHidden(
            UUID ownerId, com.aether.pets.app.config.PetsCoreConfig.VisibilityConfig vis
    ) {
        return (vis.hideInCombat() && isCombatHidden(ownerId))
                || (vis.hideWhenVanished() && visibility.isVanishedAsync(ownerId))
                || (vis.hideWhenInvisible() && visibility.isInvisibleAsync(ownerId))
                || isHiddenByGameMode(ownerId, vis.hiddenGamemodes());
    }

    Predicate<Player> buildFilter(
            UUID ownerId, Supplier<PetMode> liveModeSupplier, Supplier<PetsConfig> configSupplier
    ) {
        return viewer -> canSee(ownerId, viewer.getUniqueId(), liveModeSupplier.get(), configSupplier.get());
    }

    private boolean isHiddenByGameMode(UUID ownerId, Set<GameMode> hiddenModes) {
        if (hiddenModes.isEmpty()) {
            return false;
        }
        if (hiddenModes.contains(GameMode.SPECTATOR) && visibility.isSpectatorAsync(ownerId)) {
            return true;
        }
        PetSessionState st = PetSessionState.findState(sessions, sessionKey, ownerId);
        GameMode cached = st != null ? st.gameMode.get() : null;
        return cached != null && hiddenModes.contains(cached);
    }

    private @Nullable PetSessionState find(UUID playerId) {
        return PetSessionState.findState(sessions, sessionKey, playerId);
    }

    private @Nullable PetSessionState getOrCreate(UUID playerId) {
        AetherSession s = sessions.findOrAttachSynthetic(playerId);
        return s != null ? s.getOrCreate(sessionKey) : null;
    }
}

package com.aether.pets.app.pet;

import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.config.PetsConfig;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Lock-free pet visibility policy combining {@link PlayerVisibilityService}, shared
 * session combat-hide timers, per-owner {@link GameMode} snapshots,
 * viewer hide-others preferences, and live first-person {@code HEAD_MOUNT} hiding.
 */
final class PetVisibilityPolicy {

    private final PlayerVisibilityService visibility;
    private final SessionRegistry sessions;
    private final SessionKey<PetSessionState> sessionKey;

    PetVisibilityPolicy(
            PlayerVisibilityService visibility,
            SessionRegistry sessions, SessionKey<PetSessionState> sessionKey
    ) {
        this.visibility = Objects.requireNonNull(visibility, "visibility");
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

    boolean canSee(UUID ownerId, PetSessionState state, UUID viewerId, PetMode liveMode, PetsConfig cfg) {
        if (viewerId.equals(ownerId)
                && liveMode == PetMode.HEAD_MOUNT
                && cfg.runtime().headMount().hideFromOwner()) {
            return false;
        }
        if (!viewerId.equals(ownerId) && isHidingOthers(viewerId)) {
            return false;
        }
        if (isOwnerHidden(ownerId, state, cfg.core().visibility())) {
            return false;
        }
        return visibility.canSeeAsync(viewerId, ownerId);
    }

    private boolean isOwnerHidden(
            UUID ownerId, PetSessionState state, com.aether.pets.app.config.PetsCoreConfig.VisibilityConfig vis
    ) {
        return (vis.hideInCombat() && state.combat.active())
                || (vis.hideWhenVanished() && visibility.isVanishedAsync(ownerId))
                || (vis.hideWhenInvisible() && visibility.isInvisibleAsync(ownerId))
                || isHiddenByGameMode(ownerId, state, vis.hiddenGamemodes());
    }

    Predicate<Player> buildFilter(
            UUID ownerId, PetSessionState state, Supplier<PetMode> liveModeSupplier, Supplier<PetsConfig> configSupplier
    ) {
        return viewer -> canSee(ownerId, state, viewer.getUniqueId(), liveModeSupplier.get(), configSupplier.get());
    }

    private boolean isHiddenByGameMode(UUID ownerId, PetSessionState state, Set<GameMode> hiddenModes) {
        if (hiddenModes.isEmpty()) {
            return false;
        }
        if (hiddenModes.contains(GameMode.SPECTATOR) && visibility.isSpectatorAsync(ownerId)) {
            return true;
        }
        GameMode cached = state.gameMode.get();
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

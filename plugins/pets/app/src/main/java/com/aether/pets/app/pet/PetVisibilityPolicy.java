package com.aether.pets.app.pet;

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
import java.util.concurrent.ConcurrentHashMap;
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
    private final ConcurrentHashMap<UUID, GameMode> ownerGameModes = new ConcurrentHashMap<>();
    private final Set<UUID> showOthersSet = ConcurrentHashMap.newKeySet();

    PetVisibilityPolicy(PlayerVisibilityService visibility, CooldownStore cooldowns) {
        this.visibility = Objects.requireNonNull(visibility, "visibility");
        this.cooldowns = Objects.requireNonNull(cooldowns, "cooldowns");
    }

    void setHideOthers(UUID playerId, boolean hideOthers) {
        if (!hideOthers) {
            showOthersSet.add(playerId);
        } else {
            showOthersSet.remove(playerId);
        }
    }

    boolean isHidingOthers(UUID viewerId) {
        return !showOthersSet.contains(viewerId);
    }

    void updateGameMode(UUID playerId, GameMode gameMode) {
        ownerGameModes.put(playerId, Objects.requireNonNull(gameMode, "gameMode"));
    }

    void markCombatHidden(UUID playerId, int seconds) {
        if (seconds > 0) {
            cooldowns.setCooldown(playerId, COMBAT_HIDE_KEY, Duration.ofSeconds(seconds));
        }
    }

    long combatRemaining(UUID playerId) {
        return cooldowns.remainingNanos(playerId, COMBAT_HIDE_KEY);
    }

    boolean isCombatHidden(UUID playerId) {
        return combatRemaining(playerId) > 0L;
    }

    /** Clears only pet-owned state for {@code playerId} without disturbing other plugins' cooldowns. */
    void forgetPlayer(UUID playerId) {
        showOthersSet.remove(playerId);
        ownerGameModes.remove(playerId);
        cooldowns.reset(playerId, COMBAT_HIDE_KEY);
    }

    void clearLocalState() {
        showOthersSet.clear();
        ownerGameModes.clear();
    }

    /** Evaluates whether {@code viewerId} may currently see the pet belonging to {@code ownerId}. */
    boolean canSee(UUID ownerId, UUID viewerId, @Nullable PetMode liveMode, PetsConfig cfg) {
        if (viewerId.equals(ownerId)
                && liveMode == PetMode.HEAD_MOUNT
                && cfg.runtime().perch().hideFromOwner()) {
            return false;
        }
        if (!viewerId.equals(ownerId) && !showOthersSet.contains(viewerId)) {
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
            UUID ownerId, Supplier<@Nullable PetMode> liveModeSupplier, Supplier<PetsConfig> configSupplier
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
        GameMode cached = ownerGameModes.get(ownerId);
        return cached != null && hiddenModes.contains(cached);
    }
}

package com.aether.sky.api;

import org.bukkit.entity.Player;

/** Evaluates unlocks without changing the player's flight state. */
@FunctionalInterface
public interface IslandFlightPolicy {
    boolean allowed(Island island, Player player, boolean permitted);
}

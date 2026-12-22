package com.aether.pets.api;

import org.bukkit.entity.Player;

/**
 * Prioritized handler invoked when a player clicks a pet's interaction hitbox.
 */
public interface PetInteractionHandler {

    /** Normalized click action delivered to interaction handlers. */
    enum Type {
        LEFT_CLICK,
        RIGHT_CLICK,
        SNEAK_LEFT_CLICK,
        SNEAK_RIGHT_CLICK
    }

    /** Context passed to each handler in descending priority order until handled. */
    record Context(Player actor, ActivePet pet, Type type, boolean isOwner) {}

    String id();

    int priority();

    /** Handles the interaction, returning {@code true} to consume the event and stop chaining. */
    boolean handle(Context context);
}

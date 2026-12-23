package com.aether.pets.api;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Live runtime handle representing an active pet instance owned by a player.
 */
public interface ActivePet {

    UUID ownerUuid();

    PetDefinition definition();

    PetMode mode();

    boolean isActive();

    double x();

    double y();

    double z();

    float yaw();

    float pitch();

    @Nullable String currentActionId();

    /** Completes on the scene shard after priority and event checks. */
    java.util.concurrent.CompletableFuture<PetAction.Result> playAction(String actionId);

    /** Snapshot captured on the owning simulation shard. */
    record State(Position physics, Position display, java.util.Set<UUID> observers, PetMode mode,
                 Navigation navigation, @Nullable String action, org.bukkit.entity.@Nullable Pose pose,
                 java.util.Set<org.bukkit.inventory.EquipmentSlot> equipped) {
        public State {
            observers = java.util.Set.copyOf(observers);
            equipped = java.util.Set.copyOf(equipped);
        }
    }

    /** World-space position of the physics anchor or the displayed actor. */
    record Position(UUID world, double x, double y, double z) {}

    /** Current movement policy observed on the simulation shard. */
    enum Navigation { PREVIEW, PERCHED, PATH, IDLE, FOLLOWING }

    java.util.concurrent.CompletableFuture<State> snapshot();

    /** Completes after the active playback or preview has actually stopped. */
    java.util.concurrent.CompletableFuture<Boolean> stopAction(PetAction.StopReason reason);

    void refreshNametag();

    void refreshEquipment();
}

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

    PetAction.Result playAction(String actionId);

    void stopAction(PetAction.StopReason reason);

    void refreshNametag();

    void refreshEquipment();
}

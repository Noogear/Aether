package com.aether.pets.api;

import com.aether.core.kernel.ResourceScope;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Public service contract for querying pet templates, mutating player pet state,
 * and registering custom actions or interaction handlers.
 */
public interface PetService {

    Optional<PetDefinition> definition(String petId);

    Collection<PetDefinition> definitions();

    List<PetDefinition> unlockedDefinitions(Player player);

    Optional<ActivePet> activePet(UUID ownerUuid);

    Collection<ActivePet> activePets();

    Optional<PetUserData> userData(UUID ownerUuid);

    CompletableFuture<Boolean> switchPet(Player owner, String petId);

    void setEnabled(Player owner, boolean enabled);

    void setMode(Player owner, PetMode mode);

    void setNickname(Player owner, @Nullable String nickname);

    void setNicknameVisible(Player owner, boolean visible);

    void setRandomOnRespawn(Player owner, boolean random);

    void setHideOthers(Player owner, boolean hideOthers);

    void despawnPet(UUID ownerUuid);

    ResourceScope.Registration registerAction(PetAction action);

    ResourceScope.Registration registerInteraction(PetInteractionHandler handler);

    void reload();
}

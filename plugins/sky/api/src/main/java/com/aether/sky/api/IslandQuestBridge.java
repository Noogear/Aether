package com.aether.sky.api;

import com.aether.core.kernel.ResourceScope.Registration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Island scope, variables and team reward resolution for a quest provider. */
public interface IslandQuestBridge {
    enum Rewards { OWNER, ACTOR, ALL_MEMBERS }
    record Scope(UUID island, UUID owner, Set<UUID> members, long level) {
        public Scope { members = Set.copyOf(members); }
        public Set<UUID> recipients(Rewards policy, UUID actor) {
            return switch (policy) {
                case OWNER -> Set.of(owner);
                case ACTOR -> members.contains(actor) ? Set.of(actor) : Set.of();
                case ALL_MEMBERS -> members;
            };
        }
    }

    CompletableFuture<Scope> scope(UUID player);
    interface Provider {
        Registration register(String scope, IslandQuestBridge bridge);
        void trigger(UUID island, SkyChangeEvent.Kind action, long level);
    }
}

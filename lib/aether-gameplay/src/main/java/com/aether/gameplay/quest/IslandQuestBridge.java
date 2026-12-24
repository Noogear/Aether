package com.aether.gameplay.quest;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Shared region/island scope, team reward resolution, and event bridge SPI for quest plugins. */
@ThreadSafe
public interface IslandQuestBridge {
    /** Selects which island members receive quest completion rewards. */
    enum Rewards { OWNER, ACTOR, ALL_MEMBERS }

    /** Immutable snapshot of an island's quest context. */
    record Scope(UUID island, UUID owner, Set<UUID> members, long level) {
        public Scope {
            java.util.Objects.requireNonNull(island, "island");
            java.util.Objects.requireNonNull(owner, "owner");
            if (level < 0L) throw new IllegalArgumentException("level must be >= 0");
            members = Set.copyOf(members);
        }

        public Set<UUID> recipients(Rewards policy, UUID actor) {
            return switch (policy) {
                case OWNER -> Set.of(owner);
                case ACTOR -> actor.equals(owner) || members.contains(actor) ? Set.of(actor) : Set.of();
                case ALL_MEMBERS -> members;
            };
        }
    }

    CompletableFuture<@Nullable Scope> scope(UUID player);

    /** Implemented by an external quest plugin consuming region/island scopes and lifecycle actions. */
    @ThreadSafe
    interface Provider {
        Registration register(String scope, IslandQuestBridge bridge);

        void trigger(UUID island, String action, long level);
    }
}

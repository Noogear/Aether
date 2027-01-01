package com.aether.sky.api;

import java.util.UUID;

/** Optional progress query for the player's actual island and world. */
public interface IslandProgression {
    /** A missing or still loading track cannot be interpreted as the first stage. */
    sealed interface State permits Resolved, NotReady, NotApplicable {}
    /** The requested track is available. */
    record Resolved(int stage) implements State {}
    /** A known track is not loaded yet. */
    record NotReady(String reason) implements State {}
    /** The game has no track at this location. */
    enum NotApplicable implements State { INSTANCE }

    State progress(UUID player, UUID island, UUID world);
}

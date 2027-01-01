package com.aether.engine.protocol;

import java.util.UUID;

/** Notification from a connection's event loop. Schedule registry access on its owner thread. */
@FunctionalInterface
public interface RecipeSyncObserver {
    void sent(UUID viewer);
}

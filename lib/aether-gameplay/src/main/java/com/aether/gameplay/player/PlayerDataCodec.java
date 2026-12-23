package com.aether.gameplay.player;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Persistence adapter for {@link PlayerDataStore} bridging immutable/value player state models
 * to {@code DatabasePool} or external repositories on {@code BackgroundIoExecutor}.
 */
public interface PlayerDataCodec<T> {

    /** Loads a player's persisted state asynchronously, returning {@code null} for first-time players. */
    @Nullable T load(UUID playerId);

    /** Creates initial state for a first-time player (never returns {@code null}). */
    T createDefault(UUID playerId, String playerName);

    /** Persists a deduplicated dirty batch atomically (called on {@code BackgroundIoExecutor}). */
    void saveBatch(List<DirtyEntry<T>> batch);

    record DirtyEntry<T>(UUID playerId, T data, long sequence) {
        public DirtyEntry(UUID playerId, T data) { this(playerId, data, 0); }
    }
}

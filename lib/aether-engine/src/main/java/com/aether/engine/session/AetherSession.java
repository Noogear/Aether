package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Unified aggregate root for a connected or synthetic player session.
 * Hosts protocol lifecycle state, chunk residency, container click synchronization,
 * and O(1) array-backed {@link SessionKey} extension slots.
 */
@ThreadSafe
public interface AetherSession {

    /** Deterministic connection phase progression mirroring Minecraft's network protocol. */
    enum ProtocolPhase {
        HANDSHAKE,
        LOGIN,
        CONFIGURATION,
        PLAY,
        CLOSED
    }

    @Nullable UUID playerIdOrNull();

    UUID playerId();

    int entityId();

    ProtocolPhase phase();

    Locale locale();

    @Nullable UUID clientWorldId();

    @Nullable Player bukkitPlayer();

    boolean isDisconnected();

    boolean hasLoadedChunk(long chunkKey);

    boolean hasLoadedChunk(UUID worldId, long chunkKey);

    int consumeClickStateId(int containerId, int slotNum, int buttonNum);

    boolean isClickStale(int clickStateId, int barrierStateId);

    <T> @Nullable T get(SessionKey<T> key);

    <T> T getOrCreate(SessionKey<T> key);

    <T> void set(SessionKey<T> key, @Nullable T value);

    <T> @Nullable T remove(SessionKey<T> key);

    <T> @Nullable T update(SessionKey<T> key, UnaryOperator<@Nullable T> updater);
}

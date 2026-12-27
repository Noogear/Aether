package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Unified aggregate root for a connected or synthetic player session hosting O(1) array-backed
 * {@link SessionKey} extension slots and current world/player references.
 */
@ThreadSafe
public sealed interface AetherSession permits AetherSessionImpl {

    UUID playerId();

    @Nullable UUID clientWorldId();

    /** Raw binding, also available to protocol code before join. */
    @Nullable Player bukkitPlayer();

    /** Only available from join until the session begins detaching. */
    @Nullable Player onlinePlayer();

    /** Tests the supplied player and channel identities without exposing the underlying connection. */
    boolean matches(@Nullable Player player, @Nullable Object connectionIdentity);

    <T> @Nullable T get(SessionKey<T> key);

    <T> T getOrCreate(SessionKey<T> key);

    <T> void set(SessionKey<T> key, @Nullable T value);

    <T> @Nullable T getAndSet(SessionKey<T> key, @Nullable T value);

    <T> @Nullable T remove(SessionKey<T> key);

    <T> boolean remove(SessionKey<T> key, T expected);

    <T> @Nullable T update(SessionKey<T> key, UnaryOperator<@Nullable T> updater);
}

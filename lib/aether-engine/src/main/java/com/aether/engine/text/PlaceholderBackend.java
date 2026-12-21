package com.aether.engine.text;

import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Pluggable external placeholder bridge SPI implemented by soft hooks (e.g. {@code PlaceholderApiHook})
 * supporting generation-stamped lock-free handle pinning with zero third-party types in {@code aether-engine}.
 */
public interface PlaceholderBackend {

    /**
     * Monotonic topology generation incremented whenever external expansions register, unregister,
     * or reload. Returning {@code > 0} enables direct handle pinning in {@link CompiledPlaceholderTemplate}.
     */
    default long generation() {
        return 0L;
    }

    /** Looks up a pinnable handle for {@code namespace} (e.g. a {@code PlaceholderExpansion} instance). */
    default @Nullable Object lookupHandle(String namespace, boolean relational) {
        return null;
    }

    /** Resolves an external placeholder directly via a previously pinned handle (zero map lookup). */
    default @Nullable String resolveWithHandle(Object handle, @Nullable OfflinePlayer player, String params) {
        return null;
    }

    /** Resolves an external relational placeholder directly via a previously pinned handle. */
    default @Nullable String resolveRelationalWithHandle(Object handle, Player first, Player second, String params) {
        return null;
    }

    /** Resolves an external {@code %namespace_params%} placeholder, or {@code null} if unknown. */
    @Nullable String resolve(@Nullable OfflinePlayer player, String namespace, String params);

    /** Resolves an external relational {@code %rel_namespace_params%} placeholder, or {@code null} if unsupported. */
    default @Nullable String resolveRelational(Player first, Player second, String namespace, String params) {
        return null;
    }

    /** Called when an Aether plugin registers a local {@link CompiledNamespace} for external export. */
    default void onNamespaceRegistered(CompiledNamespace namespace) {}

    /** Called when an Aether plugin unregisters a local namespace. */
    default void onNamespaceUnregistered(String namespace) {}
}

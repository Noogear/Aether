package com.aether.engine.skin;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;

/**
 * Pluggable external skin provider SPI implemented by soft-hook bridges (e.g. {@code SkinsRestorerHook})
 * and attached to {@link SkinService#setProvider(SkinProvider)}.
 */
@ThreadSafe
public interface SkinProvider {

    /** Returns {@code true} when the external skin provider is currently enabled and ready. */
    boolean isAvailable();

    /** Blocking lookup of a player's custom skin invoked on {@code IoDomain.NETWORK} virtual threads. */
    Optional<ResolvedSkin> resolvePlayerBlocking(UUID playerId, @Nullable String lastKnownName);

    /** Blocking lookup of a named or custom skin invoked on {@code IoDomain.NETWORK} virtual threads. */
    Optional<ResolvedSkin> resolveNamedBlocking(String name);

    /** Blocking lookup or upload of a URL skin invoked on {@code IoDomain.NETWORK} virtual threads. */
    Optional<ResolvedSkin> resolveUrlBlocking(String url, boolean slim);
}

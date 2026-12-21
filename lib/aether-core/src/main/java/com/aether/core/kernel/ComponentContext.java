package com.aether.core.kernel;

import org.jspecify.annotations.Nullable;

import java.util.Optional;

/** Read/register facade passed to components during {@link ComponentLifecycle#onStart}. */
public interface ComponentContext {

    String ownerName();

    ResourceScope scope();

    <T> void register(Class<T> type, T instance);

    /** Registers a {@link Reloadable} directly into two-phase atomic reload without colliding on service type keys. */
    ResourceScope.Registration registerReloadable(Reloadable reloadable);

    <T> T get(Class<T> type);

    <T> Optional<T> find(Class<T> type);

    @Nullable <T> T findNullable(Class<T> type);
}

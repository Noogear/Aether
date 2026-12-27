package com.aether.compat.binder;

import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ResourceScope;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Context supplied to each {@link CompatModule} during compatibility module installation.
 */
public record CompatContext(Plugin hostPlugin, ComponentContainer rootContainer, ResourceScope scope) {

    /** Validates non-null context collaborators. */
    public CompatContext {
        Objects.requireNonNull(hostPlugin, "hostPlugin");
        Objects.requireNonNull(rootContainer, "rootContainer");
        Objects.requireNonNull(scope, "scope");
    }

    /** Resolves a required shared service from {@link #rootContainer()}. */
    public <T> T service(Class<T> type) {
        return rootContainer.get(Objects.requireNonNull(type, "type"));
    }

    /** Resolves an optional shared service from {@link #rootContainer()}, or {@code null} when absent. */
    public <T> @Nullable T findService(Class<T> type) {
        return rootContainer.find(Objects.requireNonNull(type, "type"));
    }
}

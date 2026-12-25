package com.aether.gameplay.integration;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.PlaceholderService;
import org.bukkit.plugin.Plugin;

import java.util.Objects;

/**
 * Classloader-safe soft-hook entry point for PlaceholderAPI 2.11.6.
 * Installs immediately if PlaceholderAPI is already enabled, attaches automatically on deferred
 * enable, and detaches cleanly on disable or scope teardown.
 */
public final class PlaceholderApiHook {

    private PlaceholderApiHook() {}

    public static ResourceScope.Registration install(
            Plugin owner,
            PlaceholderService service,
            ResourceScope scope
    ) {
        Objects.requireNonNull(service, "service");
        return SoftPluginBinder.bindScoped(
                owner,
                SoftPluginBinder.PLACEHOLDER_API,
                () -> PlaceholderApiBridge.attach(owner, service),
                scope
        );
    }
}

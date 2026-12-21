package com.aether.engine.runtime;

import com.aether.core.kernel.ComponentContainer;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single shared root container anchor installed by {@code AetherLib} so every business plugin
 * automatically inherits shared engines as an isolated child {@link ComponentContainer}.
 */
public final class AetherServiceHub {

    private static final AtomicReference<@Nullable AetherServiceHub> SHARED = new AtomicReference<>();

    private final Plugin hostPlugin;
    private final ComponentContainer rootContainer;

    private AetherServiceHub(Plugin hostPlugin, ComponentContainer rootContainer) {
        this.hostPlugin = Objects.requireNonNull(hostPlugin, "hostPlugin");
        this.rootContainer = Objects.requireNonNull(rootContainer, "rootContainer");
    }

    public static AetherServiceHub install(Plugin hostPlugin, ComponentContainer rootContainer) {
        AetherServiceHub hub = new AetherServiceHub(hostPlugin, rootContainer);
        if (!SHARED.compareAndSet(null, hub)) {
            throw new IllegalStateException("AetherServiceHub is already installed");
        }
        return hub;
    }

    public static void uninstall(Plugin hostPlugin) {
        AetherServiceHub current = SHARED.get();
        if (current != null && current.hostPlugin == hostPlugin) {
            SHARED.compareAndSet(current, null);
        }
    }

    public static @Nullable AetherServiceHub shared() {
        return SHARED.get();
    }

    /** Convenience lookup resolving a shared service from the root container when installed. */
    public static <T> @Nullable T find(Class<T> type) {
        AetherServiceHub hub = SHARED.get();
        return hub == null ? null : hub.rootContainer.find(type).orElse(null);
    }

    /** Convenience lookup requiring a shared service from the installed root container. */
    public static <T> T require(Class<T> type) {
        AetherServiceHub hub = SHARED.get();
        if (hub == null) {
            throw new IllegalStateException("AetherServiceHub is not installed (cannot resolve " + type.getName() + ")");
        }
        return hub.rootContainer.find(type)
                .orElseThrow(() -> new IllegalStateException("Service not registered: " + type.getName()));
    }

    public Plugin hostPlugin() {
        return hostPlugin;
    }

    public ComponentContainer rootContainer() {
        return rootContainer;
    }
}

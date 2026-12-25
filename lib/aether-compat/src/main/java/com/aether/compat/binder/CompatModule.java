package com.aether.compat.binder;

import com.aether.core.kernel.ResourceScope;

/**
 * Uniform contract for classloader-isolated optional third-party plugin compatibility modules.
 */
public interface CompatModule {

    /** Exact Bukkit plugin name required to activate this module's external bridge. */
    String targetPluginName();

    /** Installs provider registrations and lifecycle bindings bound to {@code ctx}. */
    ResourceScope.Registration install(CompatContext ctx);
}

package com.aether.compat.bluemap;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.gameplay.map.WebMapService;

/**
 * Classloader-isolated compatibility module connecting BlueMap to {@link WebMapService}.
 */
@ThreadSafe
public final class BlueMapCompatModule implements CompatModule {

    /** Canonical Bukkit plugin name for BlueMap. */
    public static final String PLUGIN_NAME = "BlueMap";

    /** Creates the BlueMap compatibility module. */
    public BlueMapCompatModule() {}

    @Override
    public String targetPluginName() {
        return PLUGIN_NAME;
    }

    @Override
    public ResourceScope.Registration install(CompatContext ctx) {
        WebMapService webMap = ctx.service(WebMapService.class);
        return SoftPluginBinder.bindScoped(
                ctx.hostPlugin(),
                PLUGIN_NAME,
                () -> webMap.installBackend(BlueMapBridge.create(webMap::snapshotAll), false),
                ctx.scope()
        );
    }
}

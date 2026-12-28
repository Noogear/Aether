package com.aether.compat.bluemap;

import com.aether.compat.binder.AbstractSoftCompatModule;
import com.aether.compat.binder.CompatContext;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.gameplay.map.WebMapService;

/**
 * Classloader-isolated compatibility module connecting BlueMap to {@link WebMapService}.
 */
@ThreadSafe
public final class BlueMapCompatModule extends AbstractSoftCompatModule {

    /** Canonical Bukkit plugin name for BlueMap. */
    public static final String PLUGIN_NAME = "BlueMap";

    /** Creates the BlueMap compatibility module. */
    public BlueMapCompatModule() {
        super(PLUGIN_NAME);
    }

    @Override
    protected ResourceScope.Registration attach(CompatContext ctx) {
        WebMapService webMap = ctx.service(WebMapService.class);
        return BlueMapBridge.install(webMap, ctx.service(AetherScheduler.class)::runAsync);
    }
}

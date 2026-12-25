package com.aether.compat.placeholderapi;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.engine.text.PlaceholderService;

/**
 * Classloader-isolated compatibility module connecting PlaceholderAPI to {@link PlaceholderService}.
 */
@ThreadSafe
public final class PlaceholderApiCompatModule implements CompatModule {

    /** Canonical Bukkit plugin name for PlaceholderAPI. */
    public static final String PLUGIN_NAME = "PlaceholderAPI";

    /** Creates the PlaceholderAPI compatibility module. */
    public PlaceholderApiCompatModule() {}

    @Override
    public String targetPluginName() {
        return PLUGIN_NAME;
    }

    @Override
    public ResourceScope.Registration install(CompatContext ctx) {
        PlaceholderService service = ctx.service(PlaceholderService.class);
        return SoftPluginBinder.bindScoped(
                ctx.hostPlugin(),
                PLUGIN_NAME,
                () -> PlaceholderApiBridge.attach(ctx.hostPlugin(), service),
                ctx.scope()
        );
    }
}

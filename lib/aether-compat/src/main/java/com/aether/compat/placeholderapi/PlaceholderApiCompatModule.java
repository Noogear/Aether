package com.aether.compat.placeholderapi;

import com.aether.compat.binder.AbstractSoftCompatModule;
import com.aether.compat.binder.CompatContext;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.PlaceholderService;

/**
 * Classloader-isolated compatibility module connecting PlaceholderAPI to {@link PlaceholderService}.
 */
@ThreadSafe
public final class PlaceholderApiCompatModule extends AbstractSoftCompatModule {

    /** Canonical Bukkit plugin name for PlaceholderAPI. */
    public static final String PLUGIN_NAME = "PlaceholderAPI";

    /** Creates the PlaceholderAPI compatibility module. */
    public PlaceholderApiCompatModule() {
        super(PLUGIN_NAME);
    }

    @Override
    protected ResourceScope.Registration attach(CompatContext ctx) {
        PlaceholderService service = ctx.service(PlaceholderService.class);
        return PlaceholderApiBridge.attach(ctx.hostPlugin(), service);
    }
}

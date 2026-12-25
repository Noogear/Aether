package com.aether.compat.skinsrestorer;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.engine.skin.SkinService;

/**
 * Classloader-isolated compatibility module connecting SkinsRestorer to {@link SkinService}.
 */
@ThreadSafe
public final class SkinsRestorerCompatModule implements CompatModule {

    /** Canonical Bukkit plugin name for SkinsRestorer. */
    public static final String PLUGIN_NAME = "SkinsRestorer";

    /** Creates the SkinsRestorer compatibility module. */
    public SkinsRestorerCompatModule() {}

    @Override
    public String targetPluginName() {
        return PLUGIN_NAME;
    }

    @Override
    public ResourceScope.Registration install(CompatContext ctx) {
        SkinService skinService = ctx.service(SkinService.class);
        return SoftPluginBinder.bindScoped(
                ctx.hostPlugin(),
                PLUGIN_NAME,
                () -> SkinsRestorerBridge.attach(ctx.hostPlugin(), skinService),
                ctx.scope()
        );
    }
}

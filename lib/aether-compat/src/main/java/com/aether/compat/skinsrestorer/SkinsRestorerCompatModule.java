package com.aether.compat.skinsrestorer;

import com.aether.compat.binder.AbstractSoftCompatModule;
import com.aether.compat.binder.CompatContext;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.skin.SkinService;

/**
 * Classloader-isolated compatibility module connecting SkinsRestorer to {@link SkinService}.
 */
@ThreadSafe
public final class SkinsRestorerCompatModule extends AbstractSoftCompatModule {

    /** Canonical Bukkit plugin name for SkinsRestorer. */
    public static final String PLUGIN_NAME = "SkinsRestorer";

    /** Creates the SkinsRestorer compatibility module. */
    public SkinsRestorerCompatModule() {
        super(PLUGIN_NAME);
    }

    @Override
    protected ResourceScope.Registration attach(CompatContext ctx) {
        SkinService skinService = ctx.service(SkinService.class);
        return SkinsRestorerBridge.attach(ctx.hostPlugin(), skinService);
    }
}

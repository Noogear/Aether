package com.aether.compat.luckperms;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.gameplay.permission.PermissionService;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * Classloader-isolated compatibility module connecting LuckPerms to {@link PermissionService}.
 */
@ThreadSafe
public final class LuckPermsCompatModule implements CompatModule {

    /** Canonical Bukkit plugin name for LuckPerms. */
    public static final String PLUGIN_NAME = "LuckPerms";

    /** Creates the LuckPerms compatibility module. */
    public LuckPermsCompatModule() {}

    @Override
    public String targetPluginName() {
        return PLUGIN_NAME;
    }

    @Override
    public ResourceScope.Registration install(CompatContext ctx) {
        PermissionService permissions = ctx.service(PermissionService.class);
        return SoftPluginBinder.bindScoped(
                ctx.hostPlugin(),
                PLUGIN_NAME,
                () -> attach(ctx.hostPlugin(), permissions),
                ctx.scope()
        );
    }

    private static ResourceScope.@Nullable Registration attach(Plugin owner, PermissionService permissions) {
        PermissionService.Backend lp = LuckPermsBridge.tryCreate(owner, permissions::notifyUserRecalculated);
        if (lp == null) return null;
        return permissions.installBackend(lp);
    }
}

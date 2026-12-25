package com.aether.compat.luckperms;

import com.aether.compat.binder.AbstractSoftCompatModule;
import com.aether.compat.binder.CompatContext;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.permission.PermissionService;
import org.jspecify.annotations.Nullable;

/**
 * Classloader-isolated compatibility module connecting LuckPerms to {@link PermissionService}.
 */
@ThreadSafe
public final class LuckPermsCompatModule extends AbstractSoftCompatModule {

    /** Canonical Bukkit plugin name for LuckPerms. */
    public static final String PLUGIN_NAME = "LuckPerms";

    /** Creates the LuckPerms compatibility module. */
    public LuckPermsCompatModule() {
        super(PLUGIN_NAME);
    }

    @Override
    protected ResourceScope.@Nullable Registration attach(CompatContext ctx) {
        PermissionService permissions = ctx.service(PermissionService.class);
        PermissionService.Backend lp = LuckPermsBridge.tryCreate(ctx.hostPlugin(), permissions::notifyUserRecalculated);
        return lp != null ? permissions.installBackend(lp) : null;
    }
}

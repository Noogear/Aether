package com.aether.gameplay.integration;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.skin.SkinService;
import org.bukkit.plugin.Plugin;

import java.util.Objects;

/**
 * Classloader-isolated soft integration connecting SkinsRestorer v15 to {@link SkinService}.
 */
@ThreadSafe
public final class SkinsRestorerHook {

    private SkinsRestorerHook() {}

    /** Attaches SkinsRestorer to {@code skinService} (immediately or on deferred enable) bound to {@code scope}. */
    public static Registration install(Plugin owner, SkinService skinService, ResourceScope scope) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(skinService, "skinService");
        Objects.requireNonNull(scope, "scope");
        Registration reg = SoftPluginBinder.bind(
                owner,
                SoftPluginBinder.SKINS_RESTORER,
                () -> SkinsRestorerBridge.attach(owner, skinService),
                null
        );
        return scope.register(reg::close);
    }
}

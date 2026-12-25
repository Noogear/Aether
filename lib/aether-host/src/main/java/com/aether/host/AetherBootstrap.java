package com.aether.host;

import com.aether.core.registry.RegistryHub;
import com.aether.engine.registry.EngineRegistries;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.gameplay.protection.GameplayRegistries;
import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import io.papermc.paper.plugin.bootstrap.PluginProviderContext;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Paper bootstrapper creating the instance-scoped {@link RegistryHub} before plugin enable.
 */
public final class AetherBootstrap implements PluginBootstrap {

    private final RegistryHub registryHub = createDefaultHub();

    /** Creates a {@link RegistryHub} populated with standard engine, gameplay, and view registries. */
    public static RegistryHub createDefaultHub() {
        RegistryHub hub = new RegistryHub();
        EngineRegistries.registerDefaults(hub);
        GameplayRegistries.registerDefaults(hub);
        ViewTemplates.registerInto(hub);
        return hub;
    }

    public RegistryHub registryHub() {
        return registryHub;
    }

    @Override
    public void bootstrap(BootstrapContext context) {
        // Default registries are initialized on construction so createPlugin receives a ready hub.
    }

    @Override
    public JavaPlugin createPlugin(PluginProviderContext context) {
        return new AetherHostPlugin(registryHub);
    }
}

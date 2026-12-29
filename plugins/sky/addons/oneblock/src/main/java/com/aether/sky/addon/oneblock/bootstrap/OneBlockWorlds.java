package com.aether.sky.addon.oneblock.bootstrap;

import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.Objects;

/** Registers empty OneBlock dimensions before region tick threads start. */
public final class OneBlockWorlds implements PluginBootstrap {
    @Override
    public void bootstrap(BootstrapContext context) {
        context.getLifecycleManager().registerEventHandler(LifecycleEvents.DATAPACK_DISCOVERY, event -> {
            try {
                var pack = Objects.requireNonNull(getClass().getResource("/worlds")).toURI();
                event.registrar().discoverPack(pack, "oneblock", config -> config.autoEnableOnServerStart(true));
            } catch (IOException | URISyntaxException ex) {
                throw new IllegalStateException("Cannot register oneblock dimensions", ex);
            }
        });
    }
}

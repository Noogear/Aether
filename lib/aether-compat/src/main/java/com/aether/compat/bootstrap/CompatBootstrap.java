package com.aether.compat.bootstrap;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.compat.bluemap.BlueMapCompatModule;
import com.aether.compat.craftengine.CraftEngineCompatModule;
import com.aether.compat.luckperms.LuckPermsCompatModule;
import com.aether.compat.placeholderapi.PlaceholderApiCompatModule;
import com.aether.compat.skinsrestorer.SkinsRestorerCompatModule;
import com.aether.compat.vault.VaultCompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Installs and reports status for all six built-in optional third-party plugin compatibility modules.
 */
@ThreadSafe
public final class CompatBootstrap {

    private static final List<CompatModule> DEFAULT_MODULES = List.of(
            new CraftEngineCompatModule(),
            new PlaceholderApiCompatModule(),
            new LuckPermsCompatModule(),
            new BlueMapCompatModule(),
            new VaultCompatModule(),
            new SkinsRestorerCompatModule()
    );

    private static final List<String> KNOWN_PLUGINS = List.of(
            CraftEngineCompatModule.PLUGIN_NAME,
            PlaceholderApiCompatModule.PLUGIN_NAME,
            LuckPermsCompatModule.PLUGIN_NAME,
            BlueMapCompatModule.PLUGIN_NAME,
            VaultCompatModule.PLUGIN_NAME,
            SkinsRestorerCompatModule.PLUGIN_NAME
    );

    private CompatBootstrap() {}

    /** Returns the immutable list of built-in optional compatibility modules. */
    public static List<CompatModule> defaultModules() {
        return DEFAULT_MODULES;
    }

    /** Returns the canonical Bukkit plugin names tracked by compatibility modules. */
    public static List<String> knownPluginNames() {
        return KNOWN_PLUGINS;
    }

    /** Formats a live status summary across all tracked optional plugins. */
    public static String formatStatusSummary() {
        StringBuilder sb = new StringBuilder();
        for (String name : KNOWN_PLUGINS) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(name).append('=').append(SoftPluginBinder.isEnabled(name) ? "ON" : "off");
        }
        return sb.toString();
    }

    /** Installs all built-in compatibility modules and binds their reverse-order teardown to {@code ctx.scope()}. */
    public static ResourceScope.Registration installAll(CompatContext ctx) {
        Objects.requireNonNull(ctx, "ctx");
        List<ResourceScope.Registration> installed = new ArrayList<>(DEFAULT_MODULES.size());
        try {
            for (CompatModule module : DEFAULT_MODULES) {
                installed.add(module.install(ctx));
            }
        } catch (RuntimeException | Error ex) {
            closeReverse(installed);
            throw ex;
        }
        return ctx.scope().register(() -> closeReverse(installed));
    }

    private static void closeReverse(List<ResourceScope.Registration> registrations) {
        for (int i = registrations.size() - 1; i >= 0; i--) {
            registrations.get(i).close();
        }
    }
}

package com.aether.gameplay.hook;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.ExternalHooks;
import com.aether.engine.text.PlaceholderService;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Classloader-safe soft-hook entry point for PlaceholderAPI 2.11.6.
 * Installs immediately if PlaceholderAPI is already enabled, or attaches automatically on
 * {@link PluginEnableEvent} when {@code AetherLib} loads at {@code STARTUP} before {@code POSTWORLD} hooks.
 */
public final class PlaceholderApiHook {

    private PlaceholderApiHook() {}

    public static ResourceScope.Registration install(
            Plugin owner,
            PlaceholderService service,
            ResourceScope scope
    ) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(scope, "scope");
        if (ExternalHooks.PLACEHOLDER_API.isEnabled()) {
            return PlaceholderApiBridge.install(owner, service, scope);
        }
        if (Bukkit.getServer() == null) {
            return () -> {};
        }
        AtomicBoolean active = new AtomicBoolean(true);
        AtomicReference<ResourceScope.@Nullable Registration> bridgeReg = new AtomicReference<>();
        Listener waiter = new Listener() {
            @EventHandler(priority = EventPriority.MONITOR)
            public void onPluginEnable(PluginEnableEvent event) {
                if (!ExternalHooks.PLACEHOLDER_API.pluginName().equals(event.getPlugin().getName())) return;
                if (!active.compareAndSet(true, false)) return;
                HandlerList.unregisterAll(this);
                bridgeReg.set(PlaceholderApiBridge.install(owner, service, scope));
            }
        };
        Bukkit.getPluginManager().registerEvents(waiter, owner);
        return scope.register(() -> {
            if (active.compareAndSet(true, false)) HandlerList.unregisterAll(waiter);
            ResourceScope.Registration installed = bridgeReg.getAndSet(null);
            if (installed != null) installed.close();
        });
    }
}

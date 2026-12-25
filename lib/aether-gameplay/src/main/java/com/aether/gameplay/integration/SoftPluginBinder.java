package com.aether.gameplay.integration;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Unified lifecycle binder and status probe for soft-integrated external plugins.
 * Handles immediate attach when already enabled, deferred attach on {@link PluginEnableEvent},
 * clean detach on {@link PluginDisableEvent} (or host unload), and idempotent teardown while
 * guaranteeing the bridge factory is never invoked unless the target plugin is enabled.
 */
@ThreadSafe
public final class SoftPluginBinder {

    public static final String CRAFT_ENGINE = "CraftEngine";
    public static final String PLACEHOLDER_API = "PlaceholderAPI";
    public static final String LUCK_PERMS = "LuckPerms";
    public static final String BLUE_MAP = "BlueMap";
    public static final String VAULT = "Vault";
    public static final String SKINS_RESTORER = "SkinsRestorer";

    public static final List<String> KNOWN_PLUGINS = List.of(
            CRAFT_ENGINE, PLACEHOLDER_API, LUCK_PERMS, BLUE_MAP, VAULT, SKINS_RESTORER
    );

    private SoftPluginBinder() {}

    /** Returns {@code true} if {@code pluginName} is currently enabled on a live server. */
    public static boolean isEnabled(String pluginName) {
        Objects.requireNonNull(pluginName, "pluginName");
        return Bukkit.getServer() != null && Bukkit.getPluginManager().isPluginEnabled(pluginName);
    }

    /** Formats a live status summary across all soft-integrated plugins. */
    public static String formatStatusSummary() {
        StringBuilder sb = new StringBuilder();
        for (String name : KNOWN_PLUGINS) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(name).append('=').append(isEnabled(name) ? "ON" : "off");
        }
        return sb.toString();
    }

    /**
     * Binds a soft integration to {@code targetPluginName}. The {@code attachFactory} is called only
     * while {@code targetPluginName} is enabled, keeping external classes out of the classloader when absent.
     */
    public static Registration bind(
            Plugin owner,
            String targetPluginName,
            Supplier<@Nullable Registration> attachFactory,
            @Nullable Runnable onStateChange
    ) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(targetPluginName, "targetPluginName");
        Objects.requireNonNull(attachFactory, "attachFactory");
        if (Bukkit.getServer() == null) return () -> {};
        Binding binding = new Binding(owner, targetPluginName, attachFactory, onStateChange);
        binding.install();
        return binding::close;
    }

    /**
     * Binds a soft integration to {@code targetPluginName} and owns its teardown in {@code scope}.
     */
    public static Registration bindScoped(
            Plugin owner,
            String targetPluginName,
            Supplier<@Nullable Registration> attachFactory,
            ResourceScope scope
    ) {
        Objects.requireNonNull(scope, "scope");
        Registration reg = bind(owner, targetPluginName, attachFactory, null);
        return scope.register(reg::close);
    }

    private static final class Binding implements Listener, AutoCloseable {
        private final Plugin owner;
        private final String targetName;
        private final Supplier<@Nullable Registration> attachFactory;
        private final @Nullable Runnable onStateChange;
        private final AtomicReference<@Nullable Registration> active = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        Binding(
                Plugin owner,
                String targetName,
                Supplier<@Nullable Registration> attachFactory,
                @Nullable Runnable onStateChange
        ) {
            this.owner = owner;
            this.targetName = targetName;
            this.attachFactory = attachFactory;
            this.onStateChange = onStateChange;
        }

        void install() {
            owner.getServer().getPluginManager().registerEvents(this, owner);
            if (isEnabled(targetName)) attach(false);
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginEnable(PluginEnableEvent event) {
            if (!closed.get() && targetName.equals(event.getPlugin().getName())) {
                attach(true);
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginDisable(PluginDisableEvent event) {
            if (closed.get()) return;
            Plugin disabled = event.getPlugin();
            if (disabled == owner) {
                close();
            } else if (targetName.equals(disabled.getName())) {
                detach(true);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            HandlerList.unregisterAll(this);
            detach(false);
        }

        private void attach(boolean notifyChange) {
            if (closed.get() || active.get() != null) return;
            Registration created = attachFactory.get();
            if (created == null) return;
            if (!active.compareAndSet(null, created)) {
                created.close();
                return;
            }
            if (closed.get() && active.compareAndSet(created, null)) {
                created.close();
                return;
            }
            if (notifyChange && onStateChange != null) onStateChange.run();
        }

        private void detach(boolean notifyChange) {
            Registration prev = active.getAndSet(null);
            if (prev != null) prev.close();
            if (notifyChange && !closed.get() && onStateChange != null) onStateChange.run();
        }
    }
}

package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pure plugin-lifecycle safety net invoking a registry's owner-cleanup callback automatically
 * whenever a registered child plugin is disabled.
 */
@ThreadSafe
final class ContentOwnerWatcher implements Listener, AutoCloseable {

    private final Plugin hostPlugin;
    private final Consumer<String> onOwnerDisabled;
    private final AtomicBoolean closed = new AtomicBoolean();

    ContentOwnerWatcher(Plugin hostPlugin, Consumer<String> onOwnerDisabled) {
        this.hostPlugin = Objects.requireNonNull(hostPlugin, "hostPlugin");
        this.onOwnerDisabled = Objects.requireNonNull(onOwnerDisabled, "onOwnerDisabled");
    }

    void install() {
        hostPlugin.getServer().getPluginManager().registerEvents(this, hostPlugin);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        if (closed.get()) return;
        Plugin disabled = event.getPlugin();
        if (disabled == hostPlugin) {
            close();
            return;
        }
        onOwnerDisabled.accept(disabled.getName());
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) HandlerList.unregisterAll(this);
    }
}

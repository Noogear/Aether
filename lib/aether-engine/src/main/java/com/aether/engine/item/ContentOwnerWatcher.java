package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure plugin-lifecycle safety net automatically unregistering disabled plugins' custom item/block
 * providers and shared item specs from {@link ItemRegistry} and {@link BlockRegistry}.
 */
@ThreadSafe
final class ContentOwnerWatcher implements Listener, AutoCloseable {

    private final Plugin hostPlugin;
    private final ItemRegistry items;
    private final @Nullable BlockRegistry blocks;
    private final AtomicBoolean closed = new AtomicBoolean();

    ContentOwnerWatcher(Plugin hostPlugin, ItemRegistry items, @Nullable BlockRegistry blocks) {
        this.hostPlugin = Objects.requireNonNull(hostPlugin, "hostPlugin");
        this.items = Objects.requireNonNull(items, "items");
        this.blocks = blocks;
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
        String owner = disabled.getName();
        items.unregisterOwner(owner);
        if (blocks != null) blocks.unregisterOwner(owner);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) HandlerList.unregisterAll(this);
    }
}

package com.aether.engine.skin;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.ExternalHooks;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private Bukkit listener managing live player snapshot seeding on join and
 * dynamic SkinsRestorer bridge attach/detach across plugin lifecycle transitions.
 */
@ThreadSafe
final class SkinServiceLifecycle implements Listener, AutoCloseable {

    private record ActiveSrBinding(SkinsRestorerBridge bridge, Registration eventReg) {
        void detach(SkinService service) {
            bridge.deactivate();
            eventReg.close();
            service.detachSkinsRestorer(bridge);
        }
    }

    private final Plugin hostPlugin;
    private final SkinService service;
    private final AtomicReference<@Nullable ActiveSrBinding> srBinding = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    SkinServiceLifecycle(Plugin hostPlugin, SkinService service) {
        this.hostPlugin = Objects.requireNonNull(hostPlugin, "hostPlugin");
        this.service = Objects.requireNonNull(service, "service");
    }

    void install() {
        hostPlugin.getServer().getPluginManager().registerEvents(this, hostPlugin);
        if (ExternalHooks.SKINS_RESTORER.isEnabled()) attachSkinsRestorer();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!closed.get()) service.cacheLivePlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginEnable(PluginEnableEvent event) {
        if (!closed.get() && ExternalHooks.SKINS_RESTORER.pluginName().equals(event.getPlugin().getName())) {
            attachSkinsRestorer();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        if (closed.get()) return;
        Plugin disabled = event.getPlugin();
        if (disabled == hostPlugin) close();
        else if (ExternalHooks.SKINS_RESTORER.pluginName().equals(disabled.getName())) detachSkinsRestorer();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        HandlerList.unregisterAll(this);
        detachSkinsRestorer();
    }

    private void attachSkinsRestorer() {
        if (closed.get() || srBinding.get() != null) return;
        SkinsRestorerBridge bridge = new SkinsRestorerBridge();
        Registration eventReg = bridge.subscribeApplyEvent(hostPlugin, service::handleExternalSkinApplied);
        ActiveSrBinding binding = new ActiveSrBinding(bridge, eventReg);
        if (!srBinding.compareAndSet(null, binding)) {
            binding.detach(service);
            return;
        }
        service.attachSkinsRestorer(bridge);
        if (closed.get() && srBinding.compareAndSet(binding, null)) {
            binding.detach(service);
        }
    }

    private void detachSkinsRestorer() {
        ActiveSrBinding prev = srBinding.getAndSet(null);
        if (prev != null) prev.detach(service);
    }
}

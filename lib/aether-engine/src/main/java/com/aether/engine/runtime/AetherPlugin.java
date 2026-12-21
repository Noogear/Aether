package com.aether.engine.runtime;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.kernel.ResourceScope;
import org.bukkit.Bukkit;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Unified declarative base plugin for AetherLib and every V3 thin business plugin (ARCH-05).
 * Eliminates raw {@code JavaPlugin} boilerplate and mutable static singletons.
 */
public abstract class AetherPlugin extends JavaPlugin {

    private @Nullable ComponentContainer container;
    private @Nullable AetherScheduler scheduler;

    protected void onPluginLoad() {}

    protected void onBeforeContainerStart(ComponentContainer container) {}

    protected abstract List<Object> components();

    public final ComponentContainer container() {
        ComponentContainer active = this.container;
        if (active == null) {
            throw new IllegalStateException(getName() + " container is not active");
        }
        return active;
    }

    public final AetherScheduler scheduler() {
        AetherScheduler active = this.scheduler;
        if (active == null) {
            throw new IllegalStateException(getName() + " scheduler is not active");
        }
        return active;
    }

    public final <T> T get(Class<T> type) {
        return container().get(type);
    }

    public final <T> Optional<T> find(Class<T> type) {
        return container().find(type);
    }

    public final ReloadReport reloadComponents() {
        return container().reloadAll();
    }

    /** Returns the host virtual-thread I/O bulkhead lane for {@code domain} (DB / DISK / NETWORK / GENERAL). */
    public final BackgroundIoExecutor io(BackgroundIoExecutor.IoDomain domain) {
        return container().get(BackgroundIoExecutor.class).lane(domain);
    }

    /** Creates a plugin-scoped virtual-thread I/O bulkhead that auto-drains when this plugin unloads. */
    public final BackgroundIoExecutor createIoBulkhead(String laneName, int maxConcurrentOps) {
        ComponentContainer active = container();
        BackgroundIoExecutor root = active.get(BackgroundIoExecutor.class);
        return active.scope().own(root.bulkhead(laneName, maxConcurrentOps));
    }

    /** Executes non-blocking asynchronous two-phase reload on the {@code DISK} virtual-thread bulkhead. */
    public final CompletableFuture<ReloadReport> reloadComponentsAsync() {
        ComponentContainer active = container();
        BackgroundIoExecutor io = active.findNullable(BackgroundIoExecutor.class);
        if (io != null && !io.isShutdown()) {
            return active.reloadAllAsync(io.lane(BackgroundIoExecutor.IoDomain.DISK));
        }
        return active.reloadAllAsync(task -> scheduler().runAsync(task));
    }

    /** Registers a Bukkit {@link Listener} and guarantees automatic unregistration when this plugin unloads. */
    public final ResourceScope.Registration registerListener(Listener listener) {
        Bukkit.getPluginManager().registerEvents(listener, this);
        return container().scope().onClose(() -> HandlerList.unregisterAll(listener));
    }

    /**
     * Registers a service in this plugin's container and publishes it scoped to {@link AetherServiceHub}
     * so sibling plugins can resolve it cleanly and it auto-detaches on plugin unload.
     */
    public final <T> void publishService(Class<T> type, T instance) {
        ComponentContainer active = container();
        active.register(type, instance);
        AetherServiceHub hub = AetherServiceHub.shared();
        if (hub != null && hub.rootContainer() != active) {
            hub.rootContainer().registerScoped(type, instance, active.scope());
        }
    }

    @Override
    public final void onLoad() {
        onPluginLoad();
    }

    @Override
    public final void onEnable() {
        AetherServiceHub shared = AetherServiceHub.shared();
        ComponentContainer created = (shared != null && shared.hostPlugin() != this)
                ? shared.rootContainer().createChild(getName(), this::logFailure)
                : ComponentContainer.root(getName(), this::logFailure);

        this.container = created;
        this.scheduler = new AetherScheduler(this, created.scope());
        created.register(AetherScheduler.class, this.scheduler);
        try {
            onBeforeContainerStart(created);
            List<Object> declared = components();
            created.start(declared);
            for (Object component : declared) {
                if (component instanceof Listener listener) {
                    registerListener(listener);
                }
            }
        } catch (RuntimeException | Error failure) {
            onDisable();
            throw failure;
        }
    }

    @Override
    public final void onDisable() {
        ComponentContainer active = this.container;
        this.container = null;
        this.scheduler = null;
        if (active != null) {
            try {
                active.close();
            } finally {
                AetherServiceHub.uninstall(this);
            }
        }
    }

    private void logFailure(Throwable failure) {
        getSLF4JLogger().error("Unhandled component lifecycle error in {}", getName(), failure);
    }
}

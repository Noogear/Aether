package com.aether.core.kernel;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Hierarchical component container for the host runtime (root) and business plugins (children).
 * Coordinates service lookup, lifecycle ordering, lock-serialized DAG reloads, and revision scopes.
 */
@ThreadSafe
public final class ComponentContainer implements ComponentContext, AutoCloseable {

    private final String ownerName;
    private final @Nullable ComponentContainer parent;
    private final Consumer<Throwable> errorHandler;
    private final ResourceScope scope;
    private final ResourceScope workScope;
    private final ReentrantLock reloadLock;
    private final Map<Class<?>, Object> services = new ConcurrentHashMap<>();
    private final ServiceWatcherRegistry watchers = new ServiceWatcherRegistry();
    private final List<ComponentContainer> children = new ArrayList<>();
    private final List<ComponentLifecycle> started = new ArrayList<>();
    private volatile List<Reloadable> reloadables = List.of();
    private final AtomicReference<ResourceScope> activeRevisionScope;
    private final Object commitCloseGate;
    private volatile boolean closed;

    private ComponentContainer(String ownerName, @Nullable ComponentContainer parent, Consumer<Throwable> errorHandler) {
        this.ownerName = Objects.requireNonNull(ownerName, "ownerName");
        this.parent = parent;
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.scope = new ResourceScope(errorHandler);
        this.workScope = new ResourceScope(errorHandler);
        this.commitCloseGate = parent != null ? parent.commitCloseGate : new Object();
        this.reloadLock = parent != null ? parent.reloadLock : new ReentrantLock();
        this.activeRevisionScope = new AtomicReference<>(new ResourceScope(errorHandler));
    }

    public static ComponentContainer root(String ownerName, Consumer<Throwable> errorHandler) {
        return new ComponentContainer(ownerName, null, errorHandler);
    }

    public ComponentContainer createChild(String childOwnerName, Consumer<Throwable> childErrorHandler) {
        ensureActive();
        ComponentContainer child = new ComponentContainer(childOwnerName, this, childErrorHandler);
        synchronized (children) {
            children.add(child);
        }
        return child;
    }

    public List<ComponentContainer> children() {
        synchronized (children) {
            return List.copyOf(children);
        }
    }

    @Nullable ComponentContainer findChild(String name) {
        synchronized (children) {
            for (int i = 0, n = children.size(); i < n; i++) {
                ComponentContainer child = children.get(i);
                if (child.ownerName.equalsIgnoreCase(name)) return child;
            }
        }
        return null;
    }

    public ResourceScope activeRevisionScope() {
        return activeRevisionScope.get();
    }

    /** Stops scheduled work and drains plugin workers before their stores and connection pools close. */
    public ResourceScope workScope() { return workScope; }

    @Override public String ownerName() { return ownerName; }
    @Override public ResourceScope scope() { return scope; }

    @Override
    public <T> void register(Class<T> type, T instance) {
        ensureActive();
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(instance, "instance");
        if (services.putIfAbsent(type, instance) != null) {
            throw new IllegalStateException("Service already registered in " + ownerName + ": " + type.getName());
        }
        try {
            if (instance instanceof Reloadable reloadable) addReloadable(reloadable);
            watchers.notifyAttached(type, instance, services);
        } catch (RuntimeException | Error failure) {
            unregister(type, instance);
            throw failure;
        }
    }

    /**
     * Watches registrations of {@code type} and invokes {@code binder} when present or later published.
     * Closing the returned handle or removing the watched service detaches the active binding.
     */
    public <T> ResourceScope.Registration watchService(
            Class<T> type, Function<T, ResourceScope.@Nullable Registration> binder
    ) {
        ensureActive();
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(binder, "binder");
        return watchers.watch(type, binder, services);
    }

    @Override
    public ResourceScope.Registration registerReloadable(Reloadable reloadable) {
        ensureActive();
        Objects.requireNonNull(reloadable, "reloadable");
        addReloadable(reloadable);
        return scope.register(() -> removeReloadable(reloadable));
    }

    public <T> ResourceScope.Registration registerScoped(Class<T> type, T instance, ResourceScope ownerScope) {
        register(type, instance);
        return ownerScope.register(() -> unregister(type, instance));
    }

    private void unregister(Class<?> type, Object instance) {
        if (!services.remove(type, instance)) return;
        if (instance instanceof Reloadable reloadable) removeReloadable(reloadable);
        watchers.notifyDetached(type, instance);
    }

    @Override
    public <T> T get(Class<T> type) {
        T found = find(type);
        if (found == null) throw new IllegalStateException("Missing required service in " + ownerName + ": " + type.getName());
        return found;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T find(Class<T> type) {
        Objects.requireNonNull(type, "type");
        for (ComponentContainer cur = this; cur != null; cur = cur.parent) {
            Object local = cur.services.get(type);
            if (local != null) return (T) local;
        }
        return null;
    }

    public void start(List<Object> components) {
        ensureActive();
        List<ComponentLifecycle> ordered = new ArrayList<>();
        for (Object component : components) {
            Objects.requireNonNull(component, "component");
            if (component instanceof Reloadable reloadable) addReloadable(reloadable);
            if (component instanceof ComponentLifecycle lifecycle) ordered.add(lifecycle);
        }
        ordered.sort(Comparator.comparingInt(ComponentLifecycle::priority));
        for (ComponentLifecycle lifecycle : ordered) startSingle(lifecycle);
    }

    /** Runs DAG two-phase atomic reload asynchronously on {@code ioExecutor}. */
    public CompletableFuture<ReloadReport> reloadAllAsync(Executor ioExecutor) {
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        return CompletableFuture.supplyAsync(() -> reloadAll(ioExecutor), ioExecutor);
    }

    /** Reloads this container first, then cascades sequentially across all registered children. */
    public CompletableFuture<ReloadReport> reloadCascadeAsync(Executor ioExecutor) {
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        return CompletableFuture.supplyAsync(() -> reloadCascade(ioExecutor), ioExecutor);
    }

    /** Reloads the named child container asynchronously, failing if absent. */
    public CompletableFuture<ReloadReport> reloadPluginAsync(String pluginName, Executor ioExecutor) {
        Objects.requireNonNull(pluginName, "pluginName");
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        ComponentContainer child = findChild(pluginName);
        if (child == null) {
            return CompletableFuture.completedFuture(
                    new ReloadReport.Failure("missing-plugin", List.of("Unknown plugin: " + pluginName), 0L));
        }
        return child.reloadAllAsync(ioExecutor);
    }

    /** Executes a serialized DAG two-phase reload synchronously on the calling thread. */
    public ReloadReport reloadAll() {
        return reloadAll(Runnable::run);
    }

    /** Executes a serialized DAG two-phase reload using {@code ioExecutor} for parallel layers. */
    public ReloadReport reloadAll(Executor ioExecutor) {
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        lockReload("reload:" + ownerName);
        try {
            return reloadUnlocked(ioExecutor, List.of(this));
        } finally {
            reloadLock.unlock();
        }
    }

    private ReloadReport reloadCascade(Executor ioExecutor) {
        lockReload("reload-cascade:" + ownerName);
        try {
            List<ComponentContainer> group = new ArrayList<>();
            group.add(this);
            group.addAll(children());
            return reloadUnlocked(ioExecutor, group);
        } finally {
            reloadLock.unlock();
        }
    }

    private void lockReload(String op) {
        if (reloadLock.isHeldByCurrentThread()) {
            throw new IllegalStateException("Re-entrant operation not permitted: " + op);
        }
        reloadLock.lock();
    }

    ReentrantLock reloadLock() { return reloadLock; }

    private ReloadReport reloadUnlocked(Executor ioExecutor, List<ComponentContainer> group) {
        var seen = new java.util.IdentityHashMap<Reloadable, Boolean>();
        var batches = new ArrayList<ReloadGraph.Batch>(group.size());
        var retired = new ArrayList<ResourceScope>(group.size());
        var snapshots = group.stream().map(owner -> owner.reloadables).toList();
        for (int i = 0; i < group.size(); i++) {
            var items = snapshots.get(i).stream().filter(r -> seen.put(r, true) == null).toList();
            batches.add(new ReloadGraph.Batch(items, new ResourceScope(group.get(i).errorHandler)));
        }
        try {
            return ReloadGraph.executeBatches(batches, ioExecutor, commitCloseGate,
                    () -> {
                        for (int i = 0; i < group.size(); i++) {
                            var owner = group.get(i);
                            if (owner.closed || owner.reloadables != snapshots.get(i)) return true;
                        }
                        return false;
                    }, "Container closed or registrations changed in " + ownerName,
                    errorHandler, () -> {
                        for (int i = 0; i < group.size(); i++) {
                            retired.add(group.get(i).activeRevisionScope.getAndSet(batches.get(i).scope()));
                        }
                    });
        } finally {
            if (retired.isEmpty()) {
                for (var batch : batches.reversed()) batch.scope().close();
            } else {
                for (var scope : retired.reversed()) scope.close();
            }
        }
    }

    @Override
    public void close() {
        synchronized (commitCloseGate) {
            if (closed) return;
            closed = true;
            reloadables = List.of();
        }
        if (parent != null) parent.detachChild(this);
        List<ComponentLifecycle> toStop;
        synchronized (started) {
            toStop = List.copyOf(started);
            started.clear();
        }
        for (int i = toStop.size() - 1; i >= 0; i--) stopQuietly(toStop.get(i));
        watchers.closeAll();
        try {
            activeRevisionScope.get().close();
        } finally {
            try {
                workScope.close();
            } finally {
                scope.close();
            }
        }
        services.clear();
    }

    private void detachChild(ComponentContainer child) {
        synchronized (children) {
            children.remove(child);
        }
    }

    private void startSingle(ComponentLifecycle lifecycle) {
        try {
            lifecycle.onStart(this);
            synchronized (started) {
                started.add(lifecycle);
            }
        } catch (Throwable failure) {
            close();
            if (failure instanceof Error err) throw err;
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Component failed to start: " + lifecycle.getClass().getName(), failure);
        }
    }

    private void stopQuietly(ComponentLifecycle lifecycle) {
        try {
            lifecycle.onStop();
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) throw err;
        }
    }

    private void addReloadable(Reloadable reloadable) {
        synchronized (commitCloseGate) {
            ensureActive();
            var next = new ArrayList<>(reloadables);
            next.add(reloadable);
            reloadables = List.copyOf(next);
        }
    }

    private void removeReloadable(Reloadable reloadable) {
        synchronized (commitCloseGate) {
            for (int i = reloadables.size() - 1; i >= 0; i--) {
                if (reloadables.get(i) != reloadable) continue;
                var next = new ArrayList<>(reloadables);
                next.remove(i);
                reloadables = List.copyOf(next);
                return;
            }
        }
    }

    private void ensureActive() {
        if (closed) throw new IllegalStateException("ComponentContainer '" + ownerName + "' is closed");
    }
}

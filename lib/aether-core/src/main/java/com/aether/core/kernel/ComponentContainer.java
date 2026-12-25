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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Hierarchical component container for the host runtime (root) and business plugins (children).
 * Coordinates service lookup, lifecycle ordering, {@link OperationLease}-serialized DAG reloads,
 * and {@link RevisionScope} ownership.
 */
@ThreadSafe
public final class ComponentContainer implements ComponentContext, AutoCloseable {

    private final String ownerName;
    private final @Nullable ComponentContainer parent;
    private final Consumer<Throwable> errorHandler;
    private final ResourceScope scope;
    private final OperationLease operationLease;
    private final Map<Class<?>, Object> services = new ConcurrentHashMap<>();
    private final ServiceWatcherRegistry watchers = new ServiceWatcherRegistry();
    private final List<ComponentContainer> children = new ArrayList<>();
    private final List<ComponentLifecycle> started = new ArrayList<>();
    private final List<Reloadable> reloadables = new ArrayList<>();
    private final AtomicLong revisionSeq = new AtomicLong();
    private final AtomicReference<RevisionScope> activeRevision;
    private final Object commitCloseGate = new Object();
    private volatile boolean closed;

    private ComponentContainer(String ownerName, @Nullable ComponentContainer parent, Consumer<Throwable> errorHandler) {
        this.ownerName = Objects.requireNonNull(ownerName, "ownerName");
        this.parent = parent;
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.scope = new ResourceScope(errorHandler);
        this.operationLease = parent != null ? parent.operationLease : new OperationLease();
        this.activeRevision = new AtomicReference<>(new RevisionScope(0L, errorHandler));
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

    public @Nullable ComponentContainer findChild(String name) {
        Objects.requireNonNull(name, "name");
        synchronized (children) {
            for (int i = 0, n = children.size(); i < n; i++) {
                ComponentContainer child = children.get(i);
                if (child.ownerName.equalsIgnoreCase(name)) {
                    return child;
                }
            }
        }
        return null;
    }

    public OperationLease operationLease() {
        return operationLease;
    }

    public RevisionScope activeRevision() {
        return activeRevision.get();
    }

    @Override
    public String ownerName() {
        return ownerName;
    }

    @Override
    public ResourceScope scope() {
        return scope;
    }

    @Override
    public <T> void register(Class<T> type, T instance) {
        ensureActive();
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(instance, "instance");
        Object existing = services.putIfAbsent(type, instance);
        if (existing != null) {
            throw new IllegalStateException("Service already registered in " + ownerName + ": " + type.getName());
        }
        if (instance instanceof Reloadable reloadable) {
            addReloadableUnique(reloadable);
        }
        watchers.notifyAttached(type, instance, services);
    }

    /**
     * Watches registrations of {@code type} and invokes {@code binder} when present or later published.
     * Closing the returned handle or removing the watched service detaches the active binding.
     */
    public <T> ResourceScope.Registration watchService(
            Class<T> type,
            Function<T, ResourceScope.@Nullable Registration> binder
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
        addReloadableUnique(reloadable);
        return scope.register(() -> removeReloadable(reloadable));
    }

    public <T> ResourceScope.Registration registerScoped(Class<T> type, T instance, ResourceScope ownerScope) {
        register(type, instance);
        return ownerScope.register(() -> {
            if (services.remove(type, instance)) {
                watchers.notifyDetached(type, instance);
            }
            if (instance instanceof Reloadable reloadable) {
                removeReloadable(reloadable);
            }
        });
    }

    @Override
    public <T> T get(Class<T> type) {
        T found = find(type);
        if (found == null) {
            throw new IllegalStateException("Missing required service in " + ownerName + ": " + type.getName());
        }
        return found;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T find(Class<T> type) {
        Objects.requireNonNull(type, "type");
        Object local = services.get(type);
        if (local != null) {
            return (T) local;
        }
        return parent != null ? parent.find(type) : null;
    }

    public void start(List<Object> components) {
        ensureActive();
        List<ComponentLifecycle> ordered = new ArrayList<>();
        for (Object component : components) {
            Objects.requireNonNull(component, "component");
            if (component instanceof Reloadable reloadable) {
                addReloadableUnique(reloadable);
            }
            if (component instanceof ComponentLifecycle lifecycle) {
                ordered.add(lifecycle);
            }
        }
        ordered.sort(Comparator.comparingInt(ComponentLifecycle::priority));
        for (ComponentLifecycle lifecycle : ordered) {
            startSingle(lifecycle);
        }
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
                    new ReloadReport.Failure("missing-plugin", List.of("Unknown plugin: " + pluginName), 0L)
            );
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
        try (OperationLease.Permit ignored = operationLease.acquire("reload:" + ownerName)) {
            return reloadUnlocked(ioExecutor);
        }
    }

    private ReloadReport reloadCascade(Executor ioExecutor) {
        long startNanos = System.nanoTime();
        try (OperationLease.Permit ignored = operationLease.acquire("reload-cascade:" + ownerName)) {
            ReloadReport selfReport = reloadUnlocked(ioExecutor);
            if (selfReport instanceof ReloadReport.Failure) {
                return selfReport;
            }
            int reloaded = ((ReloadReport.Success) selfReport).reloadedCount();
            List<String> errors = new ArrayList<>();
            for (ComponentContainer child : children()) {
                ReloadReport childReport = child.reloadUnlocked(ioExecutor);
                if (childReport instanceof ReloadReport.Success s) {
                    reloaded += s.reloadedCount();
                } else if (childReport instanceof ReloadReport.Failure f) {
                    for (String err : f.errors()) {
                        errors.add(child.ownerName + " -> " + err);
                    }
                }
            }
            long elapsed = System.nanoTime() - startNanos;
            return errors.isEmpty()
                    ? new ReloadReport.Success(reloaded, elapsed)
                    : new ReloadReport.Failure("cascade", errors, elapsed);
        }
    }

    private ReloadReport reloadUnlocked(Executor ioExecutor) {
        if (closed) {
            return new ReloadReport.Failure("closed", List.of("ComponentContainer '" + ownerName + "' is closed"), 0L);
        }
        List<Reloadable> snapshot;
        synchronized (reloadables) {
            snapshot = List.copyOf(reloadables);
        }
        RevisionScope nextScope = new RevisionScope(revisionSeq.incrementAndGet(), errorHandler);
        AtomicReference<@Nullable RevisionScope> retired = new AtomicReference<>();
        ReloadReport report = ReloadGraph.execute(
                snapshot,
                nextScope,
                ioExecutor,
                commitCloseGate,
                () -> closed,
                "ComponentContainer '" + ownerName + "' is closed",
                errorHandler,
                () -> retired.set(activeRevision.getAndSet(nextScope))
        );
        if (report instanceof ReloadReport.Success) {
            RevisionScope old = retired.get();
            if (old != null) {
                old.close();
            }
        } else {
            nextScope.close();
        }
        return report;
    }

    @Override
    public void close() {
        synchronized (commitCloseGate) {
            if (closed) {
                return;
            }
            closed = true;
        }
        if (parent != null) {
            parent.detachChild(this);
        }
        List<ComponentLifecycle> toStop;
        synchronized (started) {
            toStop = List.copyOf(started);
            started.clear();
        }
        for (int i = toStop.size() - 1; i >= 0; i--) {
            stopQuietly(toStop.get(i));
        }
        watchers.closeAll();
        activeRevision.get().close();
        scope.close();
        services.clear();
        synchronized (reloadables) {
            reloadables.clear();
        }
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

    private void addReloadableUnique(Reloadable reloadable) {
        synchronized (reloadables) {
            for (int i = 0, n = reloadables.size(); i < n; i++) {
                if (reloadables.get(i) == reloadable) return;
            }
            reloadables.add(reloadable);
        }
    }

    private void removeReloadable(Reloadable reloadable) {
        synchronized (reloadables) {
            for (int i = reloadables.size() - 1; i >= 0; i--) {
                if (reloadables.get(i) == reloadable) {
                    reloadables.remove(i);
                    return;
                }
            }
        }
    }

    private void ensureActive() {
        if (closed) {
            throw new IllegalStateException("ComponentContainer '" + ownerName + "' is closed");
        }
    }
}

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Hierarchical component container for AetherLib (root) and business plugins (children).
 */
@ThreadSafe
public final class ComponentContainer implements ComponentContext, AutoCloseable {

    private final String ownerName;
    private final @Nullable ComponentContainer parent;
    private final Consumer<Throwable> errorHandler;
    private final ResourceScope scope;
    private final Map<Class<?>, Object> services = new ConcurrentHashMap<>();
    private final Map<Class<?>, ConcurrentHashMap<Object, ServiceWatcher<?>>> serviceWatchers = new ConcurrentHashMap<>();
    private final List<ComponentLifecycle> started = new ArrayList<>();
    private final List<Reloadable> reloadables = new ArrayList<>();
    private final ReentrantLock reloadLock = new ReentrantLock();
    private final Object commitCloseGate = new Object();
    private volatile boolean closed;

    private ComponentContainer(String ownerName, @Nullable ComponentContainer parent, Consumer<Throwable> errorHandler) {
        this.ownerName = Objects.requireNonNull(ownerName, "ownerName");
        this.parent = parent;
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.scope = new ResourceScope(errorHandler);
    }

    public static ComponentContainer root(String ownerName, Consumer<Throwable> errorHandler) {
        return new ComponentContainer(ownerName, null, errorHandler);
    }

    public ComponentContainer createChild(String childOwnerName, Consumer<Throwable> childErrorHandler) {
        ensureActive();
        return new ComponentContainer(childOwnerName, this, childErrorHandler);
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
        notifyWatchersAttached(type, instance);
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
        ServiceWatcher<T> watcher = new ServiceWatcher<>(type, binder);
        Object token = new Object();
        serviceWatchers.computeIfAbsent(type, ignored -> new ConcurrentHashMap<>()).put(token, watcher);
        Object existing = services.get(type);
        if (existing != null) {
            watcher.attach(existing, services);
        }
        return () -> {
            ConcurrentHashMap<Object, ServiceWatcher<?>> map = serviceWatchers.get(type);
            if (map != null) {
                map.remove(token, watcher);
            }
            watcher.close();
        };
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
                notifyWatchersDetached(type, instance);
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

    /** Runs two-phase atomic reload asynchronously on {@code ioExecutor} without blocking the caller thread. */
    public CompletableFuture<ReloadReport> reloadAllAsync(Executor ioExecutor) {
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        return CompletableFuture.supplyAsync(this::reloadAll, ioExecutor);
    }

    /**
     * Executes serialized, two-phase atomic reload across all registered {@link Reloadable}s.
     * Concurrent reloads are strictly serialized; if this container closes during {@code prepare},
     * all prepared snapshots are aborted and never committed.
     */
    public ReloadReport reloadAll() {
        long startNanos = System.nanoTime();
        reloadLock.lock();
        try {
            if (closed) {
                return closedFailure(startNanos);
            }
            List<Reloadable> snapshot;
            synchronized (reloadables) {
                snapshot = List.copyOf(reloadables);
            }
            List<Reloadable.Prepared> prepared = new ArrayList<>(snapshot.size());
            for (Reloadable item : snapshot) {
                if (closed) {
                    abortPrepared(prepared);
                    return closedFailure(startNanos);
                }
                try {
                    prepared.add(item.prepareReload());
                } catch (Throwable failure) {
                    abortPrepared(prepared);
                    if (failure instanceof Error err) throw err;
                    return new ReloadReport.Failure(
                            "prepare", List.of(item.reloadName() + ": " + failure.getMessage()), System.nanoTime() - startNanos
                    );
                }
            }
            return commitUnderCloseGate(snapshot, prepared, startNanos);
        } finally {
            reloadLock.unlock();
        }
    }

    private ReloadReport commitUnderCloseGate(
            List<Reloadable> snapshot, List<Reloadable.Prepared> prepared, long startNanos
    ) {
        List<String> errors;
        synchronized (commitCloseGate) {
            if (closed) {
                abortPrepared(prepared);
                return closedFailure(startNanos);
            }
            errors = commitPrepared(snapshot, prepared);
        }
        long elapsed = System.nanoTime() - startNanos;
        return errors.isEmpty()
                ? new ReloadReport.Success(prepared.size(), elapsed)
                : new ReloadReport.Failure("commit", List.copyOf(errors), elapsed);
    }

    private ReloadReport.Failure closedFailure(long startNanos) {
        return new ReloadReport.Failure("closed", List.of("ComponentContainer '" + ownerName + "' is closed"), System.nanoTime() - startNanos);
    }

    private List<String> commitPrepared(List<Reloadable> snapshot, List<Reloadable.Prepared> prepared) {
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < prepared.size(); i++) {
            try { prepared.get(i).commit(); } catch (Throwable failure) {
                errors.add(snapshot.get(i).reloadName() + ": " + failure.getMessage());
                errorHandler.accept(failure);
                if (failure instanceof Error err) throw err;
            }
        }
        return errors;
    }

    @Override
    public void close() {
        synchronized (commitCloseGate) {
            if (closed) return;
            closed = true;
        }
        List<ComponentLifecycle> toStop;
        synchronized (started) {
            toStop = List.copyOf(started);
            started.clear();
        }
        for (int i = toStop.size() - 1; i >= 0; i--) stopQuietly(toStop.get(i));
        closeAllWatchers();
        scope.close();
        services.clear();
        synchronized (reloadables) { reloadables.clear(); }
    }

    private void notifyWatchersAttached(Class<?> type, Object instance) {
        ConcurrentHashMap<Object, ServiceWatcher<?>> map = serviceWatchers.get(type);
        if (map == null || map.isEmpty()) return;
        for (ServiceWatcher<?> watcher : map.values()) {
            watcher.attach(instance, services);
        }
    }

    private void notifyWatchersDetached(Class<?> type, Object instance) {
        ConcurrentHashMap<Object, ServiceWatcher<?>> map = serviceWatchers.get(type);
        if (map == null || map.isEmpty()) return;
        for (ServiceWatcher<?> watcher : map.values()) {
            watcher.detach(instance);
        }
    }

    private void closeAllWatchers() {
        List<ServiceWatcher<?>> toClose = new ArrayList<>();
        for (ConcurrentHashMap<Object, ServiceWatcher<?>> map : serviceWatchers.values()) {
            toClose.addAll(map.values());
            map.clear();
        }
        serviceWatchers.clear();
        for (int i = toClose.size() - 1; i >= 0; i--) {
            toClose.get(i).close();
        }
    }

    private record ActiveBinding(Object instance, ResourceScope.Registration registration) {}

    private static final class ServiceWatcher<T> implements AutoCloseable {
        private final Class<T> type;
        private final Function<T, ResourceScope.@Nullable Registration> binder;
        private final AtomicReference<@Nullable ActiveBinding> active = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        ServiceWatcher(Class<T> type, Function<T, ResourceScope.@Nullable Registration> binder) {
            this.type = type;
            this.binder = binder;
        }

        void attach(Object instance, Map<Class<?>, Object> services) {
            if (closed.get() || services.get(type) != instance) return;
            ActiveBinding current = active.get();
            if (current != null && current.instance() == instance) return;
            ResourceScope.Registration reg = binder.apply(type.cast(instance));
            if (reg == null) return;
            ActiveBinding next = new ActiveBinding(instance, reg);
            if (!active.compareAndSet(null, next)) {
                reg.close();
                return;
            }
            if ((closed.get() || services.get(type) != instance) && active.compareAndSet(next, null)) {
                reg.close();
            }
        }

        void detach(Object instance) {
            ActiveBinding current = active.get();
            if (current != null && current.instance() == instance && active.compareAndSet(current, null)) {
                current.registration().close();
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            ActiveBinding prev = active.getAndSet(null);
            if (prev != null) {
                prev.registration().close();
            }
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
            if (failure instanceof Error err) {
                throw err;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Component failed to start: " + lifecycle.getClass().getName(), failure);
        }
    }

    private void stopQuietly(ComponentLifecycle lifecycle) {
        try {
            lifecycle.onStop();
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) {
                throw err;
            }
        }
    }

    private void abortPrepared(List<Reloadable.Prepared> prepared) {
        for (int i = prepared.size() - 1; i >= 0; i--) {
            try {
                prepared.get(i).abort();
            } catch (Throwable failure) {
                errorHandler.accept(failure);
                if (failure instanceof Error err) {
                    throw err;
                }
            }
        }
    }

    private void addReloadableUnique(Reloadable reloadable) {
        synchronized (reloadables) {
            for (int i = 0, n = reloadables.size(); i < n; i++) {
                if (reloadables.get(i) == reloadable) {
                    return;
                }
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

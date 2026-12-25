package com.aether.core.kernel;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Package-private watcher registry backing {@link ComponentContainer#watchService}. */
final class ServiceWatcherRegistry {

    private final Map<Class<?>, ConcurrentHashMap<Object, ServiceWatcher<?>>> watchers = new ConcurrentHashMap<>();

    <T> ResourceScope.Registration watch(
            Class<T> type,
            Function<T, ResourceScope.@Nullable Registration> binder,
            Map<Class<?>, Object> services
    ) {
        ServiceWatcher<T> watcher = new ServiceWatcher<>(type, binder);
        Object token = new Object();
        watchers.computeIfAbsent(type, _ -> new ConcurrentHashMap<>()).put(token, watcher);
        Object existing = services.get(type);
        if (existing != null) {
            watcher.attach(existing, services);
        }
        return () -> {
            ConcurrentHashMap<Object, ServiceWatcher<?>> map = watchers.get(type);
            if (map != null) {
                map.remove(token, watcher);
            }
            watcher.close();
        };
    }

    void notifyAttached(Class<?> type, Object instance, Map<Class<?>, Object> services) {
        ConcurrentHashMap<Object, ServiceWatcher<?>> map = watchers.get(type);
        if (map == null || map.isEmpty()) {
            return;
        }
        for (ServiceWatcher<?> watcher : map.values()) {
            watcher.attach(instance, services);
        }
    }

    void notifyDetached(Class<?> type, Object instance) {
        ConcurrentHashMap<Object, ServiceWatcher<?>> map = watchers.get(type);
        if (map == null || map.isEmpty()) {
            return;
        }
        for (ServiceWatcher<?> watcher : map.values()) {
            watcher.detach(instance);
        }
    }

    void closeAll() {
        List<ServiceWatcher<?>> toClose = new ArrayList<>();
        for (ConcurrentHashMap<Object, ServiceWatcher<?>> map : watchers.values()) {
            toClose.addAll(map.values());
            map.clear();
        }
        watchers.clear();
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
            if (closed.get() || services.get(type) != instance) {
                return;
            }
            ActiveBinding current = active.get();
            if (current != null && current.instance() == instance) {
                return;
            }
            ResourceScope.Registration reg = binder.apply(type.cast(instance));
            if (reg == null) {
                return;
            }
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
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ActiveBinding prev = active.getAndSet(null);
            if (prev != null) {
                prev.registration().close();
            }
        }
    }
}

package com.aether.core.kernel;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Package-private watcher registry backing {@link ComponentContainer#watchService}. */
final class ServiceWatcherRegistry {

    private final Map<Class<?>, Set<ServiceWatcher<?>>> watchers = new ConcurrentHashMap<>();

    <T> ResourceScope.Registration watch(
            Class<T> type,
            Function<T, ResourceScope.@Nullable Registration> binder,
            Map<Class<?>, Object> services
    ) {
        ServiceWatcher<T> watcher = new ServiceWatcher<>(type, binder);
        var set = watchers.computeIfAbsent(type, _ -> ConcurrentHashMap.newKeySet());
        set.add(watcher);
        try {
            Object existing = services.get(type);
            if (existing != null) watcher.attach(existing, services);
        } catch (RuntimeException | Error failure) {
            set.remove(watcher);
            throw failure;
        }
        return () -> {
            set.remove(watcher);
            watcher.close();
        };
    }

    void notifyAttached(Class<?> type, Object instance, Map<Class<?>, Object> services) {
        Set<ServiceWatcher<?>> set = watchers.get(type);
        if (set == null || set.isEmpty()) return;
        for (ServiceWatcher<?> watcher : set) {
            watcher.attach(instance, services);
        }
    }

    void notifyDetached(Class<?> type, Object instance) {
        Set<ServiceWatcher<?>> set = watchers.get(type);
        if (set == null || set.isEmpty()) return;
        for (ServiceWatcher<?> watcher : set) {
            watcher.detach(instance);
        }
    }

    void closeAll() {
        List<ServiceWatcher<?>> toClose = new ArrayList<>();
        for (Set<ServiceWatcher<?>> set : watchers.values()) {
            toClose.addAll(set);
            set.clear();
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
        private @Nullable ActiveBinding active;
        private boolean closed;

        ServiceWatcher(Class<T> type, Function<T, ResourceScope.@Nullable Registration> binder) {
            this.type = type;
            this.binder = binder;
        }

        synchronized void attach(Object instance, Map<Class<?>, Object> services) {
            if (closed || services.get(type) != instance) return;
            if (active != null && active.instance() == instance) return;
            release();
            var reg = binder.apply(type.cast(instance));
            if (reg == null) return;
            if (closed || services.get(type) != instance) reg.close();
            else active = new ActiveBinding(instance, reg);
        }

        synchronized void detach(Object instance) {
            if (active != null && active.instance() == instance) release();
        }

        private void release() {
            ActiveBinding previous = active;
            active = null;
            if (previous != null) previous.registration().close();
        }

        @Override
        public synchronized void close() {
            closed = true;
            release();
        }
    }
}

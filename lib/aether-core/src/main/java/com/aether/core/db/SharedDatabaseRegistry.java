package com.aether.core.db;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Shared service registry allowing host plugins to expose domain database handles and table
 * registration hooks to extensions without leaking {@code com.aether.core.db.*} into plugin APIs.
 *
 * <p>Threading contract: {@link #onPublish} callbacks execute synchronously on the caller's thread
 * ({@link #publish} thread when registered earlier, or {@link #onPublish} thread when already
 * published). Listeners performing Bukkit registration or blocking I/O must dispatch explicitly.</p>
 */
@ThreadSafe
public final class SharedDatabaseRegistry {
    private static final Logger LOG = System.getLogger(SharedDatabaseRegistry.class.getName());

    /** Scoped handle granting extensions access to a domain database pool and table ordering. */
    public interface Handle {
        DatabasePool pool();

        Registration registerTable(String tableName, List<String> dependsOn, SqlSession.SqlVoidWork loader);

        String table(String logicalName);
    }

    private static final class DomainState {
        @Nullable Handle handle;
        final Set<Consumer<Handle>> listeners = new HashSet<>();

        boolean isEmpty() {
            return handle == null && listeners.isEmpty();
        }
    }

    private final ConcurrentHashMap<String, DomainState> domains = new ConcurrentHashMap<>();

    public Registration publish(String domain, Handle handle) {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(handle, "handle");
        List<Consumer<Handle>> snapshot;
        DomainState state = domains.compute(domain, (k, existing) -> {
            DomainState s = existing != null ? existing : new DomainState();
            synchronized (s) {
                if (s.handle != null) {
                    throw new IllegalStateException("Database domain already published: " + domain);
                }
                s.handle = handle;
            }
            return s;
        });
        synchronized (state) {
            snapshot = List.copyOf(state.listeners);
        }
        for (Consumer<Handle> listener : snapshot) {
            invokeSafe(domain, listener, handle);
        }
        return () -> unpublish(domain, state, handle);
    }

    /** Registers a persistent listener invoked immediately if already published, and on future re-publishes. */
    public Registration onPublish(String domain, Consumer<Handle> action) {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(action, "action");
        @Nullable Handle current;
        DomainState state = domains.compute(domain, (k, existing) -> {
            DomainState s = existing != null ? existing : new DomainState();
            synchronized (s) {
                s.listeners.add(action);
            }
            return s;
        });
        synchronized (state) {
            current = state.handle;
        }
        if (current != null) invokeSafe(domain, action, current);
        return () -> removeListener(domain, state, action);
    }

    public @Nullable Handle find(String domain) {
        DomainState state = domains.get(Objects.requireNonNull(domain, "domain"));
        if (state == null) return null;
        synchronized (state) {
            return state.handle;
        }
    }

    public Handle require(String domain) {
        Handle found = find(domain);
        if (found == null) {
            throw new IllegalStateException("Database domain not published: " + domain);
        }
        return found;
    }

    private void unpublish(String domain, DomainState state, Handle handle) {
        domains.computeIfPresent(domain, (k, existing) -> {
            if (existing != state) return existing;
            synchronized (state) {
                if (state.handle == handle) state.handle = null;
                return state.isEmpty() ? null : state;
            }
        });
    }

    private void removeListener(String domain, DomainState state, Consumer<Handle> action) {
        domains.computeIfPresent(domain, (k, existing) -> {
            if (existing != state) return existing;
            synchronized (state) {
                state.listeners.remove(action);
                return state.isEmpty() ? null : state;
            }
        });
    }

    private static void invokeSafe(String domain, Consumer<Handle> listener, Handle handle) {
        try {
            listener.accept(handle);
        } catch (RuntimeException ex) {
            LOG.log(Level.ERROR, () -> "SharedDatabaseRegistry listener failed for domain " + domain, ex);
        }
    }
}

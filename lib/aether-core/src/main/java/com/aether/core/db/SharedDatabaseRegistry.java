package com.aether.core.db;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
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

    /** Scoped handle granting extensions access to a domain database pool and table ordering. */
    public interface Handle {
        DatabasePool pool();

        /** Registers restorable domain data and its startup loader. */
        Registration registerTable(String tableName, List<String> dependsOn, SqlSession.SqlVoidWork loader);

        /** Resolves the physical name without enrolling the table in a domain restore. */
        String table(String logicalName);
    }

    private static final class DomainState {
        @Nullable Handle handle;
        final Set<Function<Handle, CompletableFuture<Void>>> listeners = new HashSet<>();
        final List<CompletableFuture<Void>> pending = new ArrayList<>();
        boolean sealed;

        CompletableFuture<Void> reserve() {
            if (sealed) throw new IllegalStateException("Database initialization already sealed");
            var ticket = new CompletableFuture<Void>();
            pending.add(ticket);
            return ticket;
        }
    }

    private record Attachment(Function<Handle, CompletableFuture<Void>> listener, CompletableFuture<Void> ticket) {
        void start(Handle handle) {
            try {
                listener.apply(handle).whenComplete((v, ex) -> {
                    if (ex == null) ticket.complete(null);
                    else ticket.completeExceptionally(ex);
                });
            } catch (RuntimeException ex) {
                ticket.completeExceptionally(ex);
            }
        }
    }

    private final Map<String, DomainState> domains = new HashMap<>();

    public Registration publish(String domain, Handle handle) {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(handle, "handle");
        var calls = new ArrayList<Attachment>();
        synchronized (domains) {
            var state = domains.computeIfAbsent(domain, ignored -> new DomainState());
            if (state.handle != null) throw new IllegalStateException("Database domain already published: " + domain);
            state.handle = handle;
            state.sealed = false;
            for (var listener : state.listeners) calls.add(new Attachment(listener, state.reserve()));
        }
        calls.forEach(call -> call.start(handle));
        return () -> {
            List<CompletableFuture<Void>> pending;
            synchronized (domains) {
                var state = domains.get(domain);
                if (state == null || state.handle != handle) return;
                state.handle = null;
                pending = List.copyOf(state.pending);
                state.pending.clear();
                if (state.listeners.isEmpty()) domains.remove(domain);
            }
            for (var ticket : pending) ticket.cancel(false);
        };
    }

    /** Closes registration for this publication and awaits every reserved migration. */
    public CompletableFuture<Void> initialized(String domain) {
        synchronized (domains) {
            var state = domains.get(domain);
            if (state == null || state.handle == null) throw new IllegalStateException("Unpublished domain " + domain);
            state.sealed = true;
            return CompletableFuture.allOf(state.pending.toArray(CompletableFuture[]::new));
        }
    }

    public Registration onPublish(String domain, Consumer<Handle> action) {
        return onPublishAsync(domain, handle -> {
            action.accept(handle);
            return CompletableFuture.completedFuture(null);
        });
    }

    /** Reserves one completion per publication before invoking the listener outside the registry lock. */
    public Registration onPublishAsync(String domain, Function<Handle, CompletableFuture<Void>> action) {
        return subscribe(domain, action, false);
    }

    /** Attaches a self-gated consumer. Only consumers joining before initialization take part in the startup barrier. */
    public Registration attachAsync(String domain, Function<Handle, CompletableFuture<Void>> action) {
        return subscribe(domain, action, true);
    }

    private Registration subscribe(String domain, Function<Handle, CompletableFuture<Void>> action, boolean late) {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(action, "action");
        Handle current;
        Attachment call;
        synchronized (domains) {
            var state = domains.computeIfAbsent(domain, ignored -> new DomainState());
            current = state.handle;
            call = current == null ? null : new Attachment(action, late && state.sealed ? new CompletableFuture<>() : state.reserve());
            state.listeners.add(action);
        }
        if (call != null) call.start(Objects.requireNonNull(current));
        return () -> {
            synchronized (domains) {
                var state = domains.get(domain);
                if (state == null) return;
                state.listeners.remove(action);
                if (state.listeners.isEmpty() && state.handle == null) domains.remove(domain);
            }
        };
    }

    public @Nullable Handle find(String domain) {
        synchronized (domains) {
            var state = domains.get(Objects.requireNonNull(domain));
            return state != null ? state.handle : null;
        }
    }

    public Handle require(String domain) {
        Handle found = find(domain);
        if (found == null) throw new IllegalStateException("Database domain not published: " + domain);
        return found;
    }
}

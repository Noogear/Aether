package com.aether.core.kernel;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Deterministic LIFO cleanup scope preventing resource leaks across plugin reloads and shutdowns.
 * Returned handles auto-detach from the scope when closed early so short-lived tasks never accumulate.
 */
@ThreadSafe
public final class ResourceScope implements AutoCloseable {

    private final LinkedHashSet<Handle> handles = new LinkedHashSet<>();
    private final Consumer<Throwable> errorHandler;
    private boolean closed;

    public ResourceScope(Consumer<Throwable> errorHandler) {
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
    }

    /** Owns {@code resource} and returns it directly (best for long-lived plugin resources). */
    public <T extends AutoCloseable> T own(T resource) {
        register(resource);
        return resource;
    }

    /** Detachable, idempotent, non-throwing scope handle returned by {@link #register(AutoCloseable)}. */
    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Owns {@code resource} and returns a detachable, idempotent handle.
     * Closing the handle early closes {@code resource} once and removes it from this scope in O(1).
     */
    public Registration register(AutoCloseable resource) {
        Objects.requireNonNull(resource, "resource");
        Handle handle = new Handle(resource);
        boolean alreadyClosed;
        synchronized (this) {
            alreadyClosed = closed;
            if (!alreadyClosed) {
                handles.add(handle);
            }
        }
        if (alreadyClosed) {
            closeQuietly(resource);
            throw new IllegalStateException("ResourceScope is already closed");
        }
        return handle;
    }

    public Registration onClose(Runnable action) {
        Objects.requireNonNull(action, "action");
        return register(action::run);
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized int size() {
        return handles.size();
    }

    @Override
    public void close() {
        List<Handle> snapshot;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            snapshot = new ArrayList<>(handles);
            handles.clear();
        }
        Throwable first = null;
        for (var handle : snapshot.reversed()) {
            try {
                handle.closeFromScope();
            } catch (RuntimeException | Error failure) {
                if (first == null) first = failure;
                else if (failure != first) first.addSuppressed(failure);
            }
        }
        if (first instanceof Error fatal) throw fatal;
        if (first instanceof RuntimeException failure) throw failure;
    }

    private synchronized void detach(Handle handle) {
        if (!closed) {
            handles.remove(handle);
        }
    }

    private void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) {
                throw err;
            }
        }
    }

    private final class Handle implements Registration {
        private final AutoCloseable delegate;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private Handle(AutoCloseable delegate) {
            this.delegate = delegate;
        }

        @Override
        public void close() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            detach(this);
            closeQuietly(delegate);
        }

        private void closeFromScope() {
            if (released.compareAndSet(false, true)) {
                closeQuietly(delegate);
            }
        }
    }
}

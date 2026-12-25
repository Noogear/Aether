package com.aether.core.kernel;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Resource lifetime bound to a single reload revision.
 * Aborted candidates close immediately; committed revisions close after replacement.
 */
@ThreadSafe
public final class RevisionScope implements AutoCloseable {

    private final long revision;
    private final ResourceScope scope;

    public RevisionScope(long revision, Consumer<Throwable> errorHandler) {
        if (revision < 0L) {
            throw new IllegalArgumentException("revision cannot be negative");
        }
        this.revision = revision;
        this.scope = new ResourceScope(Objects.requireNonNull(errorHandler, "errorHandler"));
    }

    public long revision() {
        return revision;
    }

    public ResourceScope scope() {
        return scope;
    }

    public <T extends AutoCloseable> T own(T resource) {
        return scope.own(resource);
    }

    public ResourceScope.Registration register(AutoCloseable resource) {
        return scope.register(resource);
    }

    public ResourceScope.Registration onClose(Runnable action) {
        return scope.onClose(action);
    }

    public boolean isClosed() {
        return scope.isClosed();
    }

    @Override
    public void close() {
        scope.close();
    }
}

package com.aether.core.kernel;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Mutual-exclusion lease serializing reload and lifecycle operations across a container hierarchy.
 */
@ThreadSafe
public final class OperationLease {

    private final ReentrantLock lock = new ReentrantLock();
    private volatile @Nullable String activeOperation;

    /** Acquires the lease, blocking until any active operation completes. */
    public Permit acquire(String operationName) {
        String name = validateName(operationName);
        if (lock.isHeldByCurrentThread()) {
            throw new IllegalStateException(
                    "OperationLease is already held by current thread (" + activeOperation + ")"
            );
        }
        lock.lock();
        activeOperation = name;
        return new Permit();
    }

    /** Attempts to acquire the lease without blocking, returning {@code null} when busy. */
    public @Nullable Permit tryAcquire(String operationName) {
        String name = validateName(operationName);
        if (lock.isHeldByCurrentThread() || !lock.tryLock()) {
            return null;
        }
        activeOperation = name;
        return new Permit();
    }

    public @Nullable String activeOperation() {
        return activeOperation;
    }

    public boolean isHeld() {
        return lock.isLocked();
    }

    private static String validateName(String operationName) {
        Objects.requireNonNull(operationName, "operationName");
        String trimmed = operationName.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("operationName must not be blank");
        }
        return trimmed;
    }

    /** Idempotent handle releasing the owning {@link OperationLease}. */
    public final class Permit implements AutoCloseable {
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit() {}

        @Override
        public void close() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            activeOperation = null;
            lock.unlock();
        }
    }
}

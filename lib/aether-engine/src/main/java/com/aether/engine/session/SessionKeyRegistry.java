package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Instance-scoped allocator issuing compact integer indices for {@link SessionKey}s and tracking
 * active key descriptors for ordered session teardown and world-switch resets.
 */
@ThreadSafe
public final class SessionKeyRegistry {

    private static final SessionKey<?>[] EMPTY_KEYS = new SessionKey<?>[0];

    private final Consumer<SessionKey<?>> onKeyUnregistered;
    private final Map<AssetKey, SessionKey<?>> byId = new LinkedHashMap<>();
    private int nextSlot;
    private volatile SessionKey<?>[] snapshot = EMPTY_KEYS;

    SessionKeyRegistry(Consumer<SessionKey<?>> onKeyUnregistered) {
        this.onKeyUnregistered = Objects.requireNonNull(onKeyUnregistered, "onKeyUnregistered");
    }

    public <T> SessionKey<T> register(
            String id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch
    ) {
        return register(AssetKey.parse(id), initializer, onDetach, resetOnWorldSwitch);
    }

    public synchronized <T> SessionKey<T> register(
            AssetKey id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch
    ) {
        Objects.requireNonNull(id, "id");
        if (byId.containsKey(id)) {
            throw new IllegalStateException("SessionKey already registered: " + id);
        }
        SessionKey<T> key = new SessionKey<>(nextSlot++, id, initializer, onDetach, resetOnWorldSwitch);
        byId.put(id, key);
        rebuildSnapshotLocked();
        return key;
    }

    /** Registers a key bound to {@code scope}; closing {@code scope} detaches the slot from all live sessions. */
    public <T> SessionKey<T> register(
            String id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch,
            ResourceScope scope
    ) {
        return register(AssetKey.parse(id), initializer, onDetach, resetOnWorldSwitch, scope);
    }

    public <T> SessionKey<T> register(
            AssetKey id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch,
            ResourceScope scope
    ) {
        Objects.requireNonNull(scope, "scope");
        SessionKey<T> key = register(id, initializer, onDetach, resetOnWorldSwitch);
        AtomicBoolean closed = new AtomicBoolean();
        scope.onClose(() -> {
            if (closed.compareAndSet(false, true)) {
                unregister(key);
            }
        });
        return key;
    }

    public synchronized void unregister(SessionKey<?> key) {
        Objects.requireNonNull(key, "key");
        if (!byId.remove(key.id(), key)) {
            return;
        }
        rebuildSnapshotLocked();
        onKeyUnregistered.accept(key);
    }

    @SuppressWarnings("unchecked")
    public <T> @Nullable SessionKey<T> find(AssetKey id) {
        synchronized (this) {
            return (SessionKey<T>) byId.get(id);
        }
    }

    public int size() {
        return snapshot.length;
    }

    SessionKey<?>[] snapshot() {
        return snapshot;
    }

    synchronized void clear() {
        byId.clear();
        snapshot = EMPTY_KEYS;
    }

    private void rebuildSnapshotLocked() {
        snapshot = byId.values().toArray(new SessionKey<?>[0]);
    }
}

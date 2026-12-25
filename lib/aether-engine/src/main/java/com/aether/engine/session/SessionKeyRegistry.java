package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AssetKey;
import com.aether.engine.internal.SlotKeyRegistry;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Instance-scoped allocator issuing compact integer indices for {@link SessionKey}s and tracking
 * active key descriptors for ordered session teardown and world-switch resets.
 */
@ThreadSafe
public final class SessionKeyRegistry {

    private static final SessionKey<?>[] EMPTY_KEYS = new SessionKey<?>[0];

    private final SlotKeyRegistry<SessionKey<?>> registry;

    SessionKeyRegistry(Consumer<SessionKey<?>> onKeyUnregistered) {
        this.registry = new SlotKeyRegistry<>("SessionKey", EMPTY_KEYS, onKeyUnregistered);
    }

    public <T> SessionKey<T> register(
            String id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch
    ) {
        AssetKey keyId = AssetKey.parse(id);
        return cast(registry.register(keyId, slot -> new SessionKey<>(slot, keyId, initializer, onDetach, resetOnWorldSwitch)));
    }

    /** Registers a key bound to {@code scope}; closing {@code scope} detaches the slot from all live sessions. */
    public <T> SessionKey<T> register(
            String id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch,
            ResourceScope scope
    ) {
        AssetKey keyId = AssetKey.parse(id);
        return cast(registry.register(keyId, slot -> new SessionKey<>(slot, keyId, initializer, onDetach, resetOnWorldSwitch), scope));
    }

    public void unregister(SessionKey<?> key) {
        registry.unregister(key.id(), key);
    }

    int size() {
        return registry.size();
    }

    SessionKey<?>[] snapshot() {
        return registry.snapshot();
    }

    void clear() {
        registry.clear();
    }

    @SuppressWarnings("unchecked")
    private static <T> SessionKey<T> cast(SessionKey<?> key) {
        return (SessionKey<T>) key;
    }
}

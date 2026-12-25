package com.aether.engine.world.chunk;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AssetKey;
import com.aether.engine.internal.SlotKeyRegistry;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Instance-scoped allocator assigning compact array slot indices for {@link ChunkKey}s and
 * tracking active key descriptors for ordered chunk lifecycle dispatch and teardown.
 */
@ThreadSafe
public final class ChunkKeyRegistry {

    private static final ChunkKey<?>[] EMPTY_KEYS = new ChunkKey<?>[0];

    private final SlotKeyRegistry<ChunkKey<?>> registry;

    ChunkKeyRegistry(Consumer<ChunkKey<?>> onKeyUnregistered) {
        this.registry = new SlotKeyRegistry<>("ChunkKey", EMPTY_KEYS, onKeyUnregistered);
    }

    public <T> ChunkKey<T> register(
            String id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload
    ) {
        AssetKey keyId = AssetKey.parse(id);
        return cast(registry.register(keyId, slot -> new ChunkKey<>(slot, keyId, factory, onActivate, onDeactivate, onUnload, persistAcrossUnload)));
    }

    /** Registers a chunk key owned by {@code scope}, detaching its slot from all chunks on close. */
    public <T> ChunkKey<T> register(
            String id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload,
            ResourceScope scope
    ) {
        AssetKey keyId = AssetKey.parse(id);
        return cast(registry.register(keyId, slot -> new ChunkKey<>(slot, keyId, factory, onActivate, onDeactivate, onUnload, persistAcrossUnload), scope));
    }

    public void unregister(ChunkKey<?> key) {
        registry.unregister(key.id(), key);
    }

    int size() {
        return registry.size();
    }

    ChunkKey<?>[] snapshot() {
        return registry.snapshot();
    }

    void clear() {
        registry.clear();
    }

    @SuppressWarnings("unchecked")
    private static <T> ChunkKey<T> cast(ChunkKey<?> key) {
        return (ChunkKey<T>) key;
    }
}

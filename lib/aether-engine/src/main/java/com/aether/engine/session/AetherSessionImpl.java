package com.aether.engine.session;

import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Package-private implementation of {@link AetherSession} keeping Netty and NMS primitives
 * encapsulated behind the public interface.
 */
final class AetherSessionImpl implements AetherSession {

    private final UUID playerId;
    private final Consumer<Throwable> errorHandler;
    private volatile @Nullable Connection connection;
    private volatile @Nullable Player bukkitPlayer;
    private volatile @Nullable UUID clientWorldId;
    private volatile AtomicReferenceArray<@Nullable Object> slots;

    AetherSessionImpl(UUID playerId, int initialSlotCapacity, Consumer<Throwable> errorHandler) {
        this.playerId = Objects.requireNonNull(playerId, "playerId");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.slots = new AtomicReferenceArray<>(Math.max(16, initialSlotCapacity));
    }

    @Override public UUID playerId() { return playerId; }
    @Override public @Nullable UUID clientWorldId() { return clientWorldId; }
    @Override public @Nullable Player bukkitPlayer() { return bukkitPlayer; }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T get(SessionKey<T> key) {
        AtomicReferenceArray<@Nullable Object> arr = this.slots;
        int idx = key.slot();
        return idx < arr.length() ? (T) arr.get(idx) : null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getOrCreate(SessionKey<T> key) {
        int idx = key.slot();
        AtomicReferenceArray<@Nullable Object> arr = ensureCapacity(idx);
        Object existing = arr.get(idx);
        if (existing != null) {
            return (T) existing;
        }
        var init = key.initializer();
        if (init == null) {
            throw new IllegalStateException("SessionKey has no initializer: " + key.id());
        }
        T created = Objects.requireNonNull(init.apply(this), () -> "SessionKey initializer returned null: " + key.id());
        while (true) {
            arr = ensureCapacity(idx);
            if (arr.compareAndSet(idx, null, created)) {
                return created;
            }
            Object winner = arr.get(idx);
            if (winner != null) {
                if (winner != created) {
                    invokeDetach(key, created);
                }
                return (T) winner;
            }
        }
    }

    @Override
    public <T> void set(SessionKey<T> key, @Nullable T value) {
        ensureCapacity(key.slot()).set(key.slot(), value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T getAndSet(SessionKey<T> key, @Nullable T value) {
        int idx = key.slot();
        return (T) ensureCapacity(idx).getAndSet(idx, value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T remove(SessionKey<T> key) {
        AtomicReferenceArray<@Nullable Object> arr = this.slots;
        int idx = key.slot();
        return idx < arr.length() ? (T) arr.getAndSet(idx, null) : null;
    }

    @Override
    public <T> boolean remove(SessionKey<T> key, T expected) {
        AtomicReferenceArray<@Nullable Object> arr = this.slots;
        int idx = key.slot();
        return idx < arr.length() && arr.compareAndSet(idx, expected, null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T update(SessionKey<T> key, UnaryOperator<@Nullable T> updater) {
        Objects.requireNonNull(updater, "updater");
        int idx = key.slot();
        while (true) {
            AtomicReferenceArray<@Nullable Object> arr = ensureCapacity(idx);
            T current = (T) arr.get(idx);
            T next = updater.apply(current);
            if (arr.compareAndSet(idx, current, next)) {
                return next;
            }
        }
    }

    @Nullable Connection connection() { return connection; }

    void bindChannel(@Nullable Player player, @Nullable Connection conn, @Nullable UUID worldId) {
        if (player != null) this.bukkitPlayer = player;
        if (conn != null) this.connection = conn;
        if (worldId != null) this.clientWorldId = worldId;
    }

    void onWorldSwitch(UUID newWorldId, SessionKey<?>[] activeKeys) {
        this.clientWorldId = newWorldId;
        for (SessionKey<?> key : activeKeys) {
            if (key.resetOnWorldSwitch()) {
                detachSlot(key);
            }
        }
    }

    void detachSlot(SessionKey<?> key) {
        Object removed = remove(key);
        if (removed != null) {
            invokeDetach(key, removed);
        }
    }

    void closeAndDetach(SessionKey<?>[] activeKeys) {
        for (SessionKey<?> key : activeKeys) {
            detachSlot(key);
        }
        this.connection = null;
        this.bukkitPlayer = null;
    }

    private AtomicReferenceArray<@Nullable Object> ensureCapacity(int slot) {
        AtomicReferenceArray<@Nullable Object> arr = this.slots;
        if (slot < arr.length()) {
            return arr;
        }
        synchronized (this) {
            arr = this.slots;
            if (slot < arr.length()) {
                return arr;
            }
            int nextSize = Math.max(slot + 1, arr.length() * 2);
            AtomicReferenceArray<@Nullable Object> grown = new AtomicReferenceArray<>(nextSize);
            for (int i = 0; i < arr.length(); i++) {
                grown.set(i, arr.get(i));
            }
            this.slots = grown;
            return grown;
        }
    }

    @SuppressWarnings("unchecked")
    private <T> void invokeDetach(SessionKey<T> key, Object value) {
        var onDetach = key.onDetach();
        if (onDetach == null) {
            return;
        }
        try {
            onDetach.accept((T) value);
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) {
                throw err;
            }
        }
    }
}

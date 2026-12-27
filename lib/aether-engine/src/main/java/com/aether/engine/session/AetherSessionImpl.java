package com.aether.engine.session;

import com.aether.engine.internal.SessionInternalAccess;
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
final class AetherSessionImpl implements AetherSession, SessionInternalAccess.PlaySession {

    private final UUID playerId;
    private enum Phase { PREBOUND, JOINED, CLOSED }
    private volatile Phase phase = Phase.PREBOUND;
    private final Consumer<Throwable> errorHandler;
    private volatile @Nullable Connection connection;
    private volatile @Nullable Player bukkitPlayer;
    private volatile @Nullable UUID clientWorldId;
    private static final int PAGE_SIZE = 32;
    private final AtomicReferenceArray<@Nullable Object> first = new AtomicReferenceArray<>(PAGE_SIZE);
    private volatile java.util.List<AtomicReferenceArray<@Nullable Object>> extra = java.util.List.of();

    AetherSessionImpl(UUID playerId, int initialSlotCapacity, Consumer<Throwable> errorHandler) {
        this.playerId = playerId;
        this.errorHandler = errorHandler;
        if (initialSlotCapacity > PAGE_SIZE) page(initialSlotCapacity - 1);
    }

    @Override public UUID playerId() { return playerId; }
    @Override public @Nullable UUID clientWorldId() { return clientWorldId; }
    @Override public @Nullable Player bukkitPlayer() { return bukkitPlayer; }
    @Override public @Nullable Player onlinePlayer() { return phase == Phase.JOINED ? bukkitPlayer : null; }

    @Override
    public boolean matches(@Nullable Player player, @Nullable Object connectionIdentity) {
        if (phase == Phase.CLOSED || connectionIdentity != null && connection != connectionIdentity) return false;
        if (player == null) return true;
        Player current = bukkitPlayer;
        return current == null || current == player;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T get(SessionKey<T> key) {
        int idx = key.slot();
        if (idx < PAGE_SIZE) return (T) first.get(idx);
        var arr = extraPage(idx);
        return arr == null ? null : (T) arr.get(idx % PAGE_SIZE);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getOrCreate(SessionKey<T> key) {
        int idx = key.slot();
        var arr = page(idx);
        idx %= PAGE_SIZE;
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
            if (arr.compareAndSet(idx, null, created)) {
                checkPublished(key, created);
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
        page(key.slot()).set(key.slot() % PAGE_SIZE, value);
        checkPublished(key, value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T getAndSet(SessionKey<T> key, @Nullable T value) {
        int idx = key.slot();
        T previous = (T) page(idx).getAndSet(idx % PAGE_SIZE, value);
        if (phase == Phase.CLOSED && value != null && remove(key, value)) invokeDetach(key, value);
        return previous;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T remove(SessionKey<T> key) {
        int idx = key.slot();
        var arr = findPage(idx);
        return arr == null ? null : (T) arr.getAndSet(idx % PAGE_SIZE, null);
    }

    @Override
    public <T> boolean remove(SessionKey<T> key, T expected) {
        int idx = key.slot();
        var arr = findPage(idx);
        return arr != null && arr.compareAndSet(idx % PAGE_SIZE, expected, null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T update(SessionKey<T> key, UnaryOperator<@Nullable T> updater) {
        Objects.requireNonNull(updater, "updater");
        int idx = key.slot();
        var arr = page(idx);
        idx %= PAGE_SIZE;
        while (true) {
            T current = (T) arr.get(idx);
            T next = updater.apply(current);
            if (arr.compareAndSet(idx, current, next)) {
                checkPublished(key, next);
                return next;
            }
        }
    }

    @Nullable Connection connection() { return connection; }

    @Override public @Nullable Connection playConnection() {
        return phase == Phase.JOINED ? connection : null;
    }

    // Netty can bind a channel before either the login event or the host's online-player scan.
    synchronized boolean beginJoin() {
        if (phase != Phase.PREBOUND) return false;
        phase = Phase.JOINED;
        return true;
    }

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

    private <T> void checkPublished(SessionKey<T> key, @Nullable T value) {
        if (phase != Phase.CLOSED || value == null) return;
        if (remove(key, value)) invokeDetach(key, value);
        throw new IllegalStateException("Detached session " + playerId);
    }

    void closeAndDetach(SessionKey<?>[] activeKeys) {
        synchronized (this) { phase = Phase.CLOSED; }
        for (SessionKey<?> key : activeKeys) {
            detachSlot(key);
        }
        this.connection = null;
        this.bukkitPlayer = null;
    }

    private @Nullable AtomicReferenceArray<@Nullable Object> findPage(int slot) {
        return slot < PAGE_SIZE ? first : extraPage(slot);
    }

    private @Nullable AtomicReferenceArray<@Nullable Object> extraPage(int slot) {
        int index = slot / PAGE_SIZE - 1;
        var snapshot = extra;
        return index < snapshot.size() ? snapshot.get(index) : null;
    }

    private AtomicReferenceArray<@Nullable Object> page(int slot) {
        var existing = findPage(slot);
        return existing != null ? existing : grow(slot / PAGE_SIZE);
    }

    // Only the page directory moves. In-flight updates always CAS the original cells.
    private synchronized AtomicReferenceArray<@Nullable Object> grow(int count) {
        if (extra.size() < count) {
            var pages = new java.util.ArrayList<>(extra);
            while (pages.size() < count) pages.add(new AtomicReferenceArray<>(PAGE_SIZE));
            extra = java.util.List.copyOf(pages);
        }
        return extra.get(count - 1);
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

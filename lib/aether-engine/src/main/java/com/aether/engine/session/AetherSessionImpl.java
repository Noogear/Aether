package com.aether.engine.session;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.engine.internal.ContainerClickRing;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Package-private implementation of {@link AetherSession} keeping Netty, NMS, and Moonrise
 * primitives encapsulated behind the public interface.
 */
final class AetherSessionImpl implements AetherSession {

    private final UUID playerId;
    private final Consumer<Throwable> errorHandler;
    private volatile @Nullable ConcurrentChainedLong2ObjectHashTable<Boolean> sentChunks;
    private volatile @Nullable ContainerClickRing clickRing;
    private volatile @Nullable Connection connection;
    private volatile @Nullable Player bukkitPlayer;
    private volatile @Nullable UUID clientWorldId;
    private volatile ProtocolPhase phase;
    private volatile Locale locale = Locale.ROOT;
    private volatile AtomicReferenceArray<@Nullable Object> slots;

    AetherSessionImpl(UUID playerId, int initialSlotCapacity, Consumer<Throwable> errorHandler) {
        this.playerId = Objects.requireNonNull(playerId, "playerId");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.phase = ProtocolPhase.HANDSHAKE;
        this.slots = new AtomicReferenceArray<>(Math.max(16, initialSlotCapacity));
    }

    @Override public @Nullable UUID playerIdOrNull() { return playerId; }
    @Override public UUID playerId() { return playerId; }

    @Override
    public int entityId() {
        Player p = bukkitPlayer;
        return p != null ? p.getEntityId() : -1;
    }

    @Override public ProtocolPhase phase() { return phase; }
    @Override
    public Locale locale() {
        Locale current = this.locale;
        if (current != Locale.ROOT) {
            return current;
        }
        Player p = this.bukkitPlayer;
        if (p != null) {
            try {
                Locale resolved = p.locale();
                if (resolved != null) {
                    this.locale = resolved;
                    return resolved;
                }
            } catch (UnsupportedOperationException ignored) {
                return current;
            }
        }
        return current;
    }
    @Override public @Nullable UUID clientWorldId() { return clientWorldId; }
    @Override public @Nullable Player bukkitPlayer() { return bukkitPlayer; }
    @Override public boolean isDisconnected() { return phase == ProtocolPhase.CLOSED; }

    @Override
    public boolean hasLoadedChunk(long chunkKey) {
        var table = this.sentChunks;
        return !isDisconnected() && table != null && table.containsKey(chunkKey);
    }

    @Override
    public boolean hasLoadedChunk(UUID worldId, long chunkKey) {
        var table = this.sentChunks;
        return !isDisconnected() && worldId.equals(clientWorldId) && table != null && table.containsKey(chunkKey);
    }

    @Override
    public int consumeClickStateId(int containerId, int slotNum, int buttonNum) {
        ContainerClickRing ring = this.clickRing;
        return ring != null ? ring.consumeStateId(containerId, slotNum, buttonNum) : -1;
    }

    @Override
    public boolean isClickStale(int clickStateId, int barrierStateId) {
        if (clickStateId < 0 || barrierStateId < 0) {
            return false;
        }
        return ((clickStateId - barrierStateId) & 0x7FFF) >= 16_384;
    }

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
    public <T> @Nullable T remove(SessionKey<T> key) {
        AtomicReferenceArray<@Nullable Object> arr = this.slots;
        int idx = key.slot();
        return idx < arr.length() ? (T) arr.getAndSet(idx, null) : null;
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

    ContainerClickRing clickRing() {
        return ensureClickRing();
    }

    void bindChannel(@Nullable Player player, @Nullable Connection conn, @Nullable UUID worldId) {
        if (player != null) {
            this.bukkitPlayer = player;
            Locale loc = NativeSessionBridge.localeOf(player);
            if (loc != null) this.locale = loc;
        }
        if (conn != null) this.connection = conn;
        if (worldId != null) this.clientWorldId = worldId;
    }

    void transitionPhase(ProtocolPhase next) {
        this.phase = Objects.requireNonNull(next, "next");
    }

    void markChunkSent(UUID worldId, long chunkKey) {
        if (this.clientWorldId == null) this.clientWorldId = worldId;
        if (worldId.equals(this.clientWorldId)) {
            ensureSentChunks().put(chunkKey, Boolean.TRUE);
        }
    }

    void markChunkForgotten(UUID worldId, long chunkKey) {
        var table = this.sentChunks;
        if (table != null && worldId.equals(this.clientWorldId)) {
            table.remove(chunkKey);
        }
    }

    void resetWorldChunks(UUID worldId) {
        this.clientWorldId = worldId;
        var table = this.sentChunks;
        if (table != null) {
            table.clear();
        }
    }

    void onWorldSwitch(UUID newWorldId, SessionKey<?>[] activeKeys) {
        this.clientWorldId = newWorldId;
        var table = this.sentChunks;
        if (table != null) {
            table.clear();
        }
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
        this.phase = ProtocolPhase.CLOSED;
        var table = this.sentChunks;
        if (table != null) {
            table.clear();
        }
        for (SessionKey<?> key : activeKeys) {
            detachSlot(key);
        }
        this.connection = null;
        this.bukkitPlayer = null;
    }

    private ContainerClickRing ensureClickRing() {
        ContainerClickRing ring = this.clickRing;
        if (ring != null) {
            return ring;
        }
        synchronized (this) {
            ring = this.clickRing;
            if (ring == null) {
                ring = new ContainerClickRing();
                this.clickRing = ring;
            }
            return ring;
        }
    }

    private ConcurrentChainedLong2ObjectHashTable<Boolean> ensureSentChunks() {
        ConcurrentChainedLong2ObjectHashTable<Boolean> table = this.sentChunks;
        if (table != null) {
            return table;
        }
        synchronized (this) {
            table = this.sentChunks;
            if (table == null) {
                table = new ConcurrentChainedLong2ObjectHashTable<>();
                this.sentChunks = table;
            }
            return table;
        }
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

package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Single authoritative registry of active {@link AetherSession} aggregates, their compact
 * {@link SessionKeyRegistry}, lifecycle subscribers, and instance-scoped internal capability bindings.
 */
@ThreadSafe
public final class SessionRegistry implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionRegistry.class);
    private static final AetherSessionImpl[] EMPTY_SESSIONS = new AetherSessionImpl[0];

    private final ConcurrentHashMap<UUID, AetherSessionImpl> sessions = new ConcurrentHashMap<>();
    private final Set<SessionListener> listeners = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Class<?>, Object> capabilities = new ConcurrentHashMap<>();
    private final SessionKeyRegistry keys;
    private final boolean autoCreateSynthetic;
    private final Consumer<Throwable> errorHandler;
    private final SessionLifecycleListener lifecycleListener = new SessionLifecycleListener(this);
    private final Object snapshotLock = new Object();
    private volatile AetherSessionImpl[] onlineSnapshot = EMPTY_SESSIONS;

    public SessionRegistry() {
        this(false, SessionRegistry::logError);
    }

    /** Creates an isolated standalone registry that auto-materializes synthetic sessions for tests. */
    public static SessionRegistry forStandalone() {
        return new SessionRegistry(true, SessionRegistry::logError);
    }

    private SessionRegistry(boolean autoCreateSynthetic, Consumer<Throwable> errorHandler) {
        this.autoCreateSynthetic = autoCreateSynthetic;
        this.errorHandler = errorHandler;
        this.keys = new SessionKeyRegistry(this::detachKeyFromAll);
        bindCapability(SessionInternalAccess.class, new InternalAccessBridge());
    }

    public SessionKeyRegistry keys() {
        return keys;
    }

    public @Nullable AetherSession find(UUID playerId) {
        return sessions.get(Objects.requireNonNull(playerId, "playerId"));
    }

    /** Returns the joined player, excluding synthetic and prebound sessions. */
    public @Nullable Player onlinePlayer(UUID playerId) {
        AetherSession session = find(playerId);
        return session == null ? null : session.onlinePlayer();
    }

    /** Excludes a replaced player object with the same UUID. */
    public @Nullable AetherSession findOnline(Player player) {
        var session = find(player.getUniqueId());
        return session != null && session.onlinePlayer() == player ? session : null;
    }

    public AetherSession require(UUID playerId) {
        AetherSession found = find(playerId);
        if (found == null) {
            throw new NoSuchElementException("No active AetherSession for " + playerId);
        }
        return found;
    }

    /** Returns an existing session or creates a synthetic session when running in standalone mode. */
    public @Nullable AetherSession findOrAttachSynthetic(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        AetherSessionImpl existing = sessions.get(playerId);
        if (existing != null) {
            return existing;
        }
        return autoCreateSynthetic ? attachSynthetic(playerId, null) : null;
    }

    /** Creates or returns a synthetic session (useful for headless tests and simulated actors). */
    public AetherSession attachSynthetic(UUID playerId, @Nullable UUID worldId) {
        Objects.requireNonNull(playerId, "playerId");
        return bindSession(playerId, null, null, worldId);
    }

    public AetherSession[] onlineSnapshot() {
        return onlineSnapshot;
    }

    public Registration addListener(SessionListener listener) {
        Objects.requireNonNull(listener, "listener");
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    public Registration addListener(SessionListener listener, ResourceScope scope) {
        Objects.requireNonNull(scope, "scope");
        return scope.own(addListener(listener));
    }

    /** Installs the single centralized Bukkit join/world-switch/quit listener. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(lifecycleListener, owner);
        return () -> HandlerList.unregisterAll(lifecycleListener);
    }

    public AetherSession attachPlayer(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        UUID worldId = NativeSessionBridge.worldIdOf(player);
        Connection conn = NativeSessionBridge.connectionOf(player);
        var previous = sessions.get(playerId);
        Player current = previous == null ? null : previous.bukkitPlayer();
        Connection prior = previous == null ? null : previous.connection();
        if (current != null && current != player) detachPlayer(current);
        else if (prior != null && prior != conn) detach(playerId, null, prior);
        AetherSessionImpl session = bindSession(playerId, player, conn, worldId);
        if (session.beginJoin()) notifyJoin(session, player);
        return session;
    }

    public void onWorldChanged(Player player, @Nullable UUID previousWorldId) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        var session = sessions.get(playerId);
        if (session == null || session.bukkitPlayer() != player) return;
        UUID newWorldId = Objects.requireNonNull(NativeSessionBridge.worldIdOf(player), "newWorldId");
        session.onWorldSwitch(newWorldId, keys.snapshot());
        notifyWorldSwitch(session, player, previousWorldId, newWorldId);
    }

    public void detachPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        detach(playerId, null, null);
    }

    void detachPlayer(Player player) {
        detach(player.getUniqueId(), player, null);
    }

    private void detach(UUID playerId, @Nullable Player player, @Nullable Connection connection) {
        AetherSessionImpl removed;
        synchronized (snapshotLock) {
            removed = sessions.get(playerId);
            if (removed == null || player != null && removed.bukkitPlayer() != player
                    || connection != null && removed.connection() != connection) return;
            sessions.remove(playerId);
            rebuildSnapshotLocked();
        }
        finish(removed, keys.snapshot());
    }

    private void finish(AetherSessionImpl session, SessionKey<?>[] activeKeys) {
        session.closeAndDetach(activeKeys);
        notifyQuit(session);
    }

    public <T> void bindCapability(Class<T> type, T instance) {
        capabilities.put(Objects.requireNonNull(type, "type"), Objects.requireNonNull(instance, "instance"));
    }

    @SuppressWarnings("unchecked")
    public <T> T requireCapability(Class<T> type) {
        T found = (T) capabilities.get(Objects.requireNonNull(type, "type"));
        if (found == null) {
            throw new IllegalStateException("Missing capability in SessionRegistry: " + type.getName());
        }
        return found;
    }

    public <T> void unbindCapability(Class<T> type, T instance) {
        capabilities.remove(Objects.requireNonNull(type, "type"), Objects.requireNonNull(instance, "instance"));
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(lifecycleListener);
        SessionKey<?>[] activeKeys = keys.snapshot();
        AetherSessionImpl[] snapshot;
        synchronized (snapshotLock) {
            snapshot = onlineSnapshot;
            sessions.clear();
            onlineSnapshot = EMPTY_SESSIONS;
        }
        for (AetherSessionImpl impl : snapshot) finish(impl, activeKeys);
        listeners.clear();
        keys.clear();
        capabilities.clear();
    }

    private AetherSessionImpl bindSession(UUID id, @Nullable Player player, @Nullable Connection connection, @Nullable UUID world) {
        synchronized (snapshotLock) {
            var session = sessions.get(id);
            if (session == null) {
                session = new AetherSessionImpl(id, Math.max(16, keys.size() + 4), errorHandler);
                session.bindChannel(player, connection, world);
                sessions.put(id, session);
                rebuildSnapshotLocked();
            } else {
                session.bindChannel(player, connection, world);
            }
            return session;
        }
    }

    private void rebuildSnapshotLocked() {
        onlineSnapshot = sessions.isEmpty() ? EMPTY_SESSIONS : sessions.values().toArray(EMPTY_SESSIONS);
    }

    private void detachKeyFromAll(SessionKey<?> key) {
        for (AetherSessionImpl impl : onlineSnapshot) {
            impl.detachSlot(key);
        }
    }

    private void notifyJoin(AetherSession session, Player player) {
        for (SessionListener listener : listeners) {
            try {
                listener.onJoin(session, player);
            } catch (Throwable failure) {
                errorHandler.accept(failure);
                if (failure instanceof Error err) throw err;
            }
        }
    }

    private void notifyWorldSwitch(
            AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId
    ) {
        for (SessionListener listener : listeners) {
            try {
                listener.onWorldSwitch(session, player, previousWorldId, newWorldId);
            } catch (Throwable failure) {
                errorHandler.accept(failure);
                if (failure instanceof Error err) throw err;
            }
        }
    }

    private void notifyQuit(AetherSession session) {
        if (listeners.isEmpty()) return;
        for (SessionListener listener : listeners) {
            try {
                listener.onQuit(session);
            } catch (Throwable failure) {
                errorHandler.accept(failure);
                if (failure instanceof Error err) throw err;
            }
        }
    }

    private static void logError(Throwable failure) {
        LOG.error("Session callback error", failure);
    }

    private final class InternalAccessBridge implements SessionInternalAccess {
        private volatile @Nullable PlayerPacketObserver packetObserver;

        @Override
        public @Nullable Connection connectionOf(UUID playerId) {
            AetherSessionImpl s = sessions.get(playerId);
            return s != null ? s.connection() : null;
        }

        @Override
        public void prebind(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID initialWorld) {
            synchronized (snapshotLock) {
                if (!sessions.containsKey(playerId)) bindSession(playerId, player, conn, initialWorld);
            }
        }

        @Override
        public void endPlaySession(UUID playerId, @Nullable Connection connection) {
            detach(playerId, null, connection);
        }

        @Override
        public @Nullable PlayerPacketObserver packetObserver() {
            return packetObserver;
        }

        @Override
        public void setPacketObserver(@Nullable PlayerPacketObserver observer) {
            this.packetObserver = observer;
        }
    }
}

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
    private static final AetherSession[] EMPTY_SESSIONS = new AetherSession[0];

    private final ConcurrentHashMap<UUID, AetherSessionImpl> sessions = new ConcurrentHashMap<>();
    private final Set<SessionListener> listeners = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Class<?>, Object> capabilities = new ConcurrentHashMap<>();
    private final SessionKeyRegistry keys;
    private final boolean autoCreateSynthetic;
    private final Consumer<Throwable> errorHandler;
    private final SessionLifecycleListener lifecycleListener = new SessionLifecycleListener(this);
    private final Object snapshotLock = new Object();
    private volatile AetherSession[] onlineSnapshot = EMPTY_SESSIONS;

    public SessionRegistry() {
        this(false, SessionRegistry::logError);
    }

    /** Creates an isolated standalone registry that auto-materializes synthetic sessions for tests. */
    public static SessionRegistry forStandalone() {
        return new SessionRegistry(true, SessionRegistry::logError);
    }

    private SessionRegistry(boolean autoCreateSynthetic, Consumer<Throwable> errorHandler) {
        this.autoCreateSynthetic = autoCreateSynthetic;
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.keys = new SessionKeyRegistry(this::detachKeyFromAll);
        bindCapability(SessionInternalAccess.class, new InternalAccessBridge());
    }

    public SessionKeyRegistry keys() {
        return keys;
    }

    public @Nullable AetherSession find(UUID playerId) {
        return sessions.get(Objects.requireNonNull(playerId, "playerId"));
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
        AetherSessionImpl session = getOrCreateSession(playerId);
        session.bindChannel(null, null, worldId);
        return session;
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

    public void attachOnlinePlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) {
            attachPlayer(player);
        }
    }

    public AetherSession attachPlayer(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        UUID worldId = NativeSessionBridge.worldIdOf(player);
        Connection conn = NativeSessionBridge.connectionOf(player);
        AetherSessionImpl session = getOrCreateSession(playerId);
        session.bindChannel(player, conn, worldId);
        notifyJoin(session, player);
        return session;
    }

    public void onWorldChanged(Player player, @Nullable UUID previousWorldId) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        UUID newWorldId = Objects.requireNonNull(NativeSessionBridge.worldIdOf(player), "newWorldId");
        AetherSessionImpl session = getOrCreateSession(playerId);
        session.bindChannel(player, NativeSessionBridge.connectionOf(player), newWorldId);
        session.onWorldSwitch(newWorldId, keys.snapshot());
        notifyWorldSwitch(session, player, previousWorldId, newWorldId);
    }

    public void detachPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        AetherSessionImpl removed = removeSession(playerId);
        if (removed == null) {
            return;
        }
        removed.closeAndDetach(keys.snapshot());
        notifyQuit(removed);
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
        AetherSession[] snapshot = onlineSnapshot;
        sessions.clear();
        onlineSnapshot = EMPTY_SESSIONS;
        for (AetherSession session : snapshot) {
            if (session instanceof AetherSessionImpl impl) {
                impl.closeAndDetach(activeKeys);
                notifyQuit(impl);
            }
        }
        listeners.clear();
        keys.clear();
        capabilities.clear();
    }

    private AetherSessionImpl getOrCreateSession(UUID playerId) {
        AetherSessionImpl existing = sessions.get(playerId);
        if (existing != null) {
            return existing;
        }
        synchronized (snapshotLock) {
            existing = sessions.get(playerId);
            if (existing != null) {
                return existing;
            }
            AetherSessionImpl created = new AetherSessionImpl(playerId, Math.max(16, keys.size() + 4), errorHandler);
            sessions.put(playerId, created);
            rebuildSnapshotLocked();
            return created;
        }
    }

    private @Nullable AetherSessionImpl removeSession(UUID playerId) {
        synchronized (snapshotLock) {
            AetherSessionImpl removed = sessions.remove(playerId);
            if (removed != null) {
                rebuildSnapshotLocked();
            }
            return removed;
        }
    }

    private void rebuildSnapshotLocked() {
        onlineSnapshot = sessions.isEmpty() ? EMPTY_SESSIONS : sessions.values().toArray(EMPTY_SESSIONS);
    }

    private void detachKeyFromAll(SessionKey<?> key) {
        for (AetherSession session : onlineSnapshot) {
            if (session instanceof AetherSessionImpl impl) {
                impl.detachSlot(key);
            }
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
        public void bindChannel(UUID playerId, @Nullable Player player, @Nullable Connection conn, @Nullable UUID worldId) {
            getOrCreateSession(playerId).bindChannel(player, conn, worldId);
        }

        @Override
        public void onChannelInactive(UUID playerId) {
            detachPlayer(playerId);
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

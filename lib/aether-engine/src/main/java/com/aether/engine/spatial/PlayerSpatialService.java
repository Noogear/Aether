package com.aether.engine.spatial;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import net.minecraft.network.Connection;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Shared off-main-thread player position, world, and client-loaded-chunk service backed directly by
 * {@link ProtocolPipeline}'s Netty duplex observer and {@link SessionRegistry} compact session slots.
 */
@HotPath
@ThreadSafe
public final class PlayerSpatialService implements AutoCloseable {

    private final SessionRegistry sessions;
    private final SessionInternalAccess sessionInternal;
    private final ShardedEventLoopGroup loops;
    private final SessionKey<PlayerSpatialRecord> spatialKey;
    private final PlayerChunkIndex chunkIndex = new PlayerChunkIndex();
    private final Set<Consumer<Player>> scaleObservers = ConcurrentHashMap.newKeySet();
    private final Set<PlayerSpatialListener> publicListeners = ConcurrentHashMap.newKeySet();
    private final Set<PlayerPacketObserver> internalObservers = ConcurrentHashMap.newKeySet();
    private final PlayerPacketObserver nettyObserver = new NettyObserverBridge();
    private final SpatialTrackAccess internalAccess;

    public PlayerSpatialService(ProtocolPipeline pipeline) {
        Objects.requireNonNull(pipeline, "pipeline");
        this.sessions = pipeline.sessions();
        this.sessionInternal = sessions.requireCapability(SessionInternalAccess.class);
        this.loops = pipeline.eventLoops();
        this.spatialKey = sessions.keys().register("aether:spatial_record", null, this::detachRecord, false);
        this.internalAccess = new SpatialTrackBridge(this, sessions, spatialKey, chunkIndex, internalObservers, nettyObserver, loops);
        sessions.bindCapability(SpatialTrackAccess.class, this.internalAccess);
        sessionInternal.setPacketObserver(this.nettyObserver);
    }

    public SessionRegistry sessions() {
        return sessions;
    }

    @HotPath
    public boolean readPose(UUID playerId, PlayerPose out) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(out, "out");
        PlayerSpatialRecord rec = findRecord(playerId);
        return rec != null && !rec.disconnected && rec.readPose(out);
    }

    public @Nullable PlayerSpatialSnapshot snapshot(UUID playerId) {
        PlayerSpatialRecord rec = findRecord(playerId);
        return rec != null && !rec.disconnected ? rec.readSnapshot() : null;
    }

    public boolean hasLoadedChunk(UUID playerId, UUID worldId, int chunkX, int chunkZ) {
        return hasLoadedChunk(playerId, worldId, PackedPos.packChunk(chunkX, chunkZ));
    }

    public boolean hasLoadedChunk(UUID playerId, UUID worldId, long chunkKey) {
        PlayerSpatialRecord rec = findRecord(playerId);
        return rec != null && !rec.disconnected && rec.hasSentChunk(worldId, chunkKey);
    }

    public boolean hasLoadedChunk(Player player, UUID worldId, long chunkKey) {
        PlayerSpatialRecord rec = findRecord(player.getUniqueId());
        if (rec != null && !rec.disconnected) {
            return rec.hasSentChunk(worldId, chunkKey);
        }
        return PlayerSpatialRecord.moonriseHasSentChunk(player, worldId, chunkKey);
    }

    public boolean isTracked(UUID playerId) {
        PlayerSpatialRecord rec = findRecord(playerId);
        return rec != null && !rec.disconnected;
    }

    public int trackedPlayerCount() {
        int count = 0;
        for (AetherSession session : sessions.onlineSnapshot()) {
            PlayerSpatialRecord rec = session.get(spatialKey);
            if (rec != null && !rec.disconnected) {
                count++;
            }
        }
        return count;
    }

    public long topologyVersion() {
        return chunkIndex.topologyVersion();
    }

    @HotPath
    public void forEachTrackedInRadius(
            UUID worldId, double x, double z, double radiusBlocks, Consumer<UUID> visitor
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(visitor, "visitor");
        chunkIndex.forEachInRadius(worldId, x, z, radiusBlocks, visitor);
    }

    public ResourceScope.Registration addListener(PlayerSpatialListener listener) {
        Objects.requireNonNull(listener, "listener");
        publicListeners.add(listener);
        return () -> publicListeners.remove(listener);
    }

    public void attachPlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) {
            attachOnlinePlayer(player);
        }
    }

    public ResourceScope.Registration onScaleChanged(Consumer<Player> observer) {
        scaleObservers.add(observer);
        return () -> scaleObservers.remove(observer);
    }

    @Override
    public void close() {
        sessionInternal.setPacketObserver(null);
        sessions.unbindCapability(SpatialTrackAccess.class, internalAccess);
        publicListeners.clear();
        scaleObservers.clear();
        internalObservers.clear();
        for (AetherSession session : sessions.onlineSnapshot()) {
            PlayerSpatialRecord rec = session.remove(spatialKey);
            if (rec != null) {
                detachRecord(rec);
            }
        }
        sessions.keys().unregister(spatialKey);
        chunkIndex.clear();
    }

    @Nullable PlayerSpatialRecord findRecord(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(spatialKey) : null;
    }

    private void attachOnlinePlayer(Player player) {
        UUID playerId = player.getUniqueId();
        UUID worldId = (player instanceof CraftPlayer craft) ? craft.getHandle().level().uuid : player.getWorld().getUID();
        Connection conn = (player instanceof CraftPlayer craft) ? craft.getHandle().connection.connection : null;
        sessionInternal.bindChannel(playerId, player, conn, worldId);
        PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
        rec.seedFromOnlinePlayer(player);
        PlayerSpatialSnapshot snap = rec.readSnapshot();
        if (snap != null) {
            chunkIndex.syncPosition(rec, worldId, snap.x(), snap.z());
            notifyCoarsePosition(rec, playerId, player, conn, worldId, snap.x(), snap.y(), snap.z());
        }
    }

    private PlayerSpatialRecord getOrCreate(
            UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId
    ) {
        AetherSession session = sessions.find(playerId);
        if (session == null) {
            sessionInternal.bindChannel(playerId, player, conn, worldId);
            session = sessions.require(playerId);
        }
        PlayerSpatialRecord rec = session.get(spatialKey);
        if (rec == null) {
            PlayerSpatialRecord created = new PlayerSpatialRecord(playerId, player, conn, worldId);
            rec = Objects.requireNonNull(session.update(spatialKey, cur -> cur != null ? cur : created));
        }
        if (player != null) rec.player = player;
        if (conn != null) rec.connection = conn;
        return rec;
    }

    private void detachRecord(PlayerSpatialRecord rec) {
        if (rec.disconnected) {
            return;
        }
        rec.disconnected = true;
        chunkIndex.removePlayer(rec);
        rec.sentChunks.clear();
    }

    private void notifyCoarsePosition(
            PlayerSpatialRecord rec, UUID playerId, @Nullable Player player,
            @Nullable Connection conn, UUID worldId, double x, double y, double z
    ) {
        for (PlayerPacketObserver obs : internalObservers) {
            obs.onPlayerPosition(playerId, player, conn, worldId, x, y, z);
        }
        schedulePublicPosition(rec);
    }

    private void schedulePublicPosition(PlayerSpatialRecord rec) {
        if (publicListeners.isEmpty()) return;
        if (rec.positionNotifyPending.compareAndSet(false, true)) {
            loops.executeFor(rec.playerId, () -> {
                rec.positionNotifyPending.set(false);
                PlayerSpatialSnapshot snap = rec.readSnapshot();
                if (!rec.disconnected && snap != null) {
                    for (PlayerSpatialListener listener : publicListeners) listener.onPositionChanged(snap);
                }
            });
        }
    }

    private final class NettyObserverBridge implements PlayerPacketObserver {
        @Override
        public void onScaleChanged(Player player) {
            for (var observer : scaleObservers) observer.accept(player);
        }

        @Override
        public void onPlayerWorldReset(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            chunkIndex.removePlayer(rec);
            rec.resetWorld(worldId);
            for (PlayerPacketObserver obs : internalObservers) obs.onPlayerWorldReset(playerId, player, conn, worldId);
            if (!publicListeners.isEmpty()) {
                loops.executeFor(playerId, () -> {
                    for (PlayerSpatialListener l : publicListeners) l.onWorldReset(playerId, worldId);
                });
            }
        }

        @Override
        public void onPlayerChunkSent(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId, int cx, int cz) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            rec.sentChunks.put(PackedPos.packChunk(cx, cz), Boolean.TRUE);
            for (PlayerPacketObserver obs : internalObservers) obs.onPlayerChunkSent(playerId, player, conn, worldId, cx, cz);
            if (!publicListeners.isEmpty()) {
                loops.executeFor(playerId, () -> {
                    for (PlayerSpatialListener l : publicListeners) l.onChunkLoaded(playerId, worldId, cx, cz);
                });
            }
        }

        @Override
        public void onPlayerChunkForgotten(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId, int cx, int cz) {
            PlayerSpatialRecord rec = findRecord(playerId);
            if (rec == null || !worldId.equals(rec.worldId)) return;
            rec.sentChunks.remove(PackedPos.packChunk(cx, cz));
            for (PlayerPacketObserver obs : internalObservers) obs.onPlayerChunkForgotten(playerId, player, conn, worldId, cx, cz);
            if (!publicListeners.isEmpty()) {
                loops.executeFor(playerId, () -> {
                    for (PlayerSpatialListener l : publicListeners) l.onChunkUnloaded(playerId, worldId, cx, cz);
                });
            }
        }

        @Override
        public boolean hasPositionObservers() {
            return !internalObservers.isEmpty() || !publicListeners.isEmpty();
        }

        @Override
        public void onPlayerPosition(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId, double x, double y, double z) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            rec.updatePosition(worldId, x, y, z);
            chunkIndex.syncPosition(rec, worldId, x, z);
            notifyCoarsePosition(rec, playerId, player, conn, worldId, x, y, z);
        }

        @Override
        public void onPlayerPose(
                UUID playerId, @Nullable Player player, @Nullable Connection conn,
                UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround
        ) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            rec.updatePose(worldId, x, y, z, yaw, pitch, onGround);
            chunkIndex.syncPosition(rec, worldId, x, z);
        }

        @Override
        public void onPlayerPoseAndPosition(
                UUID playerId, @Nullable Player player, @Nullable Connection conn,
                UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround,
                boolean hasPosition, boolean emitCoarse
        ) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            rec.updatePose(worldId, x, y, z, yaw, pitch, onGround);
            if (hasPosition || rec.indexedWorldId == null) {
                chunkIndex.syncPosition(rec, worldId, x, z);
            }
            if (emitCoarse) {
                notifyCoarsePosition(rec, playerId, player, conn, worldId, x, y, z);
            }
        }

        @Override
        public void onPlayerInput(UUID playerId, byte inputFlags, boolean jumpEdge) {
            PlayerSpatialRecord rec = findRecord(playerId);
            if (rec != null && !rec.disconnected) {
                rec.updateInput(inputFlags, jumpEdge);
            }
        }

        @Override
        public void onPlayerDisconnected(UUID playerId) {
            AetherSession session = sessions.find(playerId);
            PlayerSpatialRecord removed = session != null ? session.remove(spatialKey) : null;
            if (removed != null) {
                detachRecord(removed);
            }
            for (PlayerPacketObserver obs : internalObservers) obs.onPlayerDisconnected(playerId);
            if (!publicListeners.isEmpty()) {
                loops.executeFor(playerId, () -> {
                    for (PlayerSpatialListener l : publicListeners) l.onDisconnected(playerId);
                });
            }
        }
    }
}

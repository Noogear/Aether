package com.aether.engine.spatial;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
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
import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket.AttributeSnapshot;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPoseChangeEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * Shared off-main-thread player position, world, and client-loaded-chunk service backed directly by
 * {@link ProtocolPipeline}'s Netty duplex observer and {@link SessionRegistry} compact session slots.
 */
@HotPath
@ThreadSafe
public final class PlayerSpatialService implements AutoCloseable {

    /** Initial membership and subsequent chunk transitions, coalesced on the player's shard. */
    @FunctionalInterface
    public interface ChunkObserver {
        void onChunkChanged(UUID playerId, UUID worldId, int chunkX, int chunkZ);
    }

    /** Coalesced movement samples, including each chunk crossing. No Bukkit access on the ingress thread. */
    @FunctionalInterface
    public interface PositionObserver {
        void changed(UUID playerId, UUID worldId, double x, double y, double z);
    }

    public ResourceScope.Registration onPositionChanged(PositionObserver listener) {
        Objects.requireNonNull(listener);
        var observer = new SpatialTrackAccess.SpatialObserver() {
            @Override public void onPositionChanged(UUID id, UUID world, double x, double y, double z) {
                listener.changed(id, world, x, y, z);
            }
        };
        internalObservers.add(observer);
        return () -> internalObservers.remove(observer);
    }

    private record FloorWatch(UUID world, int y, Consumer<UUID> listener) {}

    private final SessionRegistry sessions;
    private final SessionInternalAccess sessionInternal;
    private final ShardedEventLoopGroup loops;
    private final SessionKey<PlayerSpatialRecord> spatialKey;
    private final PlayerChunkIndex chunkIndex = new PlayerChunkIndex();
    private volatile boolean listening;
    private final Set<ChunkObserver> chunkObservers = ConcurrentHashMap.newKeySet();
    private final Set<FloorWatch> floors = ConcurrentHashMap.newKeySet();
    private final Set<SpatialTrackAccess.SpatialObserver> internalObservers = ConcurrentHashMap.newKeySet();
    private final SpatialListener listener = new SpatialListener();
    private final BiFunction<Player, @Nullable Pose, EntityDimensions> dimensions;
    private final ToDoubleFunction<Player> scale;
    private final SpatialTrackAccess internalAccess;

    public PlayerSpatialService(ProtocolPipeline pipeline) {
        this(pipeline, (player, target) -> {
            var handle = ((CraftPlayer) player).getHandle();
            return handle.getDefaultDimensions(target != null ? target : handle.getPose());
        }, player -> ((CraftPlayer) player).getHandle().getScale());
    }

    PlayerSpatialService(ProtocolPipeline pipeline, BiFunction<Player, @Nullable Pose, EntityDimensions> dimensions,
                         ToDoubleFunction<Player> scale) {
        this.scale = Objects.requireNonNull(scale, "scale");
        this.dimensions = Objects.requireNonNull(dimensions, "dimensions");
        Objects.requireNonNull(pipeline, "pipeline");
        this.sessions = pipeline.sessions();
        this.sessionInternal = sessions.requireCapability(SessionInternalAccess.class);
        this.loops = pipeline.eventLoops();
        this.spatialKey = sessions.keys().register("aether:spatial_record", null, this::detachRecord, false);
        this.internalAccess = new SpatialTrackBridge(this, sessions, spatialKey, chunkIndex, internalObservers, listener, loops);
        sessions.bindCapability(SpatialTrackAccess.class, this.internalAccess);
        sessionInternal.setPacketObserver(this.listener);
    }

    public SessionRegistry sessions() {
        return sessions;
    }

    @HotPath
    public boolean readPose(UUID playerId, PlayerPose out) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(out, "out");
        PlayerSpatialRecord rec = findRecord(playerId);
        return rec != null && rec.readPose(out);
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

    public ResourceScope.Registration onChunkChanged(ChunkObserver listener) {
        Objects.requireNonNull(listener, "listener");
        chunkObservers.add(listener);
        return () -> chunkObservers.remove(listener);
    }

    /** Downward crossings are independent of horizontal movement and scene deadbands. */
    public ResourceScope.Registration onDescendBelow(UUID worldId, int y, Consumer<UUID> listener) {
        var watch = new FloorWatch(Objects.requireNonNull(worldId), y, Objects.requireNonNull(listener));
        floors.add(watch);
        return () -> floors.remove(watch);
    }

    /** Registers the entity-side source for on-demand pose samples with the host. */
    public void registerEvents(Plugin host) {
        host.getServer().getPluginManager().registerEvents(listener, host);
        listening = true;
    }

    /**
     * The first consumer samples immediately on the player's owning region. Overlapping consumers
     * share the live sample until the last registration closes, even across world changes.
     */
    @RegionThreadOnly
    public TrackedPose trackEyeHeight(Player player) {
        var session = sessions.find(player.getUniqueId());
        if (!listening || session == null || session.bukkitPlayer() != player || !player.isOnline() || !player.isValid()) {
            throw new IllegalStateException("Eye height requires an active player session");
        }
        var record = recordFor(session, player, null, player.getWorld().getUID());
        return new TrackedPose(record, record.acquireEyeHeight(player, dimensions, scale));
    }

    /** Session-bound pose reader. It cannot follow a UUID onto a different connection. */
    public static final class TrackedPose implements ResourceScope.Registration {
        private volatile @Nullable PlayerSpatialRecord record;
        private final double initialEyeHeight;

        private TrackedPose(PlayerSpatialRecord record, double height) {
            this.initialEyeHeight = height;
            this.record = record;
        }

        public double initialEyeHeight() { return initialEyeHeight; }

        /** Returns false when closed, disconnected, or waiting for a fresh position or eye height. */
        @HotPath
        public boolean readPose(PlayerPose out) {
            var current = record;
            return current != null && current.readPose(out) && !Double.isNaN(out.eyeHeight());
        }

        @Override
        public synchronized void close() {
            if (record == null) return;
            record.releaseEyeHeight();
            record = null;
        }
    }

    @Override
    public void close() {
        listening = false;
        sessionInternal.setPacketObserver(null);
        sessions.unbindCapability(SpatialTrackAccess.class, internalAccess);
        chunkObservers.clear();
        floors.clear();
        HandlerList.unregisterAll(listener);
        internalObservers.clear();
        sessions.keys().unregister(spatialKey);
        chunkIndex.clear();
    }

    @Nullable PlayerSpatialRecord findRecord(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(spatialKey) : null;
    }

    @RegionThreadOnly
    public void attachOnlinePlayer(Player player) {
        var sp = ((CraftPlayer) player).getHandle();
        var conn = sp.connection.connection;
        var channel = conn.channel;
        if (channel == null || !channel.isActive()) return;
        UUID id = player.getUniqueId(), world = sp.level().uuid;
        PlayerSpatialRecord rec = getOrCreate(id, player, conn, world);
        if (rec == null) return;
        rec.seedFromMoonrise(sp);
        double x = sp.getX(), y = sp.getY(), z = sp.getZ();
        float yaw = sp.getYRot(), pitch = sp.getXRot();
        boolean ground = sp.onGround();
        channel.eventLoop().execute(() -> {
            if (!channel.isActive() || rec.connection != conn || rec.player != player || findRecord(id) != rec) return;
            if (!rec.seedPose(world, x, y, z, yaw, pitch, ground)) return;
            if (chunkIndex.syncPosition(rec, world, x, z)) scheduleChunkChange(rec);
            notifyCoarsePosition(id, world, x, y, z);
        });
    }

    private @Nullable PlayerSpatialRecord getOrCreate(
            UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId
    ) {
        AetherSession session = sessions.find(playerId);
        if (session == null) {
            sessionInternal.prebind(playerId, player, conn, worldId);
            session = sessions.find(playerId);
        }
        if (session == null || !session.matches(player, conn)) return null;
        return recordFor(session, player, conn, worldId);
    }

    private PlayerSpatialRecord recordFor(
            AetherSession session, @Nullable Player player, @Nullable Connection conn, UUID worldId
    ) {
        PlayerSpatialRecord rec = session.get(spatialKey);
        if (rec == null) {
            rec = Objects.requireNonNull(session.update(spatialKey, current -> current != null ? current
                    : new PlayerSpatialRecord(session.playerId(), player, conn, worldId)));
        }
        if (player != null && player != rec.player) rec.player = player;
        if (conn != null && conn != rec.connection) rec.connection = conn;
        return rec;
    }

    private void detachRecord(PlayerSpatialRecord rec) {
        if (rec.disconnected) {
            return;
        }
        rec.disconnected = true;
        rec.clearEyeHeight();
        chunkIndex.removePlayer(rec);
        rec.sentChunks.clear();
    }

    private void notifyCoarsePosition(
            UUID playerId, UUID worldId, double x, double y, double z
    ) {
        for (SpatialTrackAccess.SpatialObserver obs : internalObservers) {
            obs.onPositionChanged(playerId, worldId, x, y, z);
        }
    }

    private void notifyDescent(PlayerSpatialRecord rec, UUID worldId, double previousY, double y) {
        if (floors.isEmpty() || Math.floor(previousY) == Math.floor(y)) return;
        for (var watch : floors) {
            if (y < watch.y && (previousY >= watch.y || Double.isNaN(previousY)) && watch.world.equals(worldId)) {
                loops.executeFor(rec.playerId, () -> {
                    if (!rec.disconnected && worldId.equals(rec.indexedWorldId) && floors.contains(watch)) {
                        watch.listener.accept(rec.playerId);
                    }
                });
            }
        }
    }

    private void scheduleChunkChange(PlayerSpatialRecord rec) {
        if (chunkObservers.isEmpty() || rec.chunkRefresh.pending()) return;
        rec.chunkRefresh.submit(loops.shardFor(rec.playerId), () -> {
            UUID worldId;
            long key;
            synchronized (rec) {
                worldId = rec.indexedWorldId;
                if (rec.disconnected || worldId == null) return;
                key = rec.indexedChunkKey;
            }
            for (var listener : chunkObservers) {
                listener.onChunkChanged(rec.playerId, worldId, PackedPos.chunkX(key), PackedPos.chunkZ(key));
            }
        });
    }

    final class SpatialListener implements PlayerPacketObserver, Listener {
        @EventHandler(priority = EventPriority.MONITOR)
        public void onPoseChange(EntityPoseChangeEvent event) {
            // DATA_POSE still holds the previous pose until this event returns.
            if (!(event.getEntity() instanceof Player player)) return;
            var record = findRecord(player.getUniqueId());
            if (record != null) record.updateDimensions(player, event.getPose(), dimensions, scale);
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onWorldRemove(EntityRemoveFromWorldEvent event) {
            if (!(event.getEntity() instanceof Player player)) return;
            var record = findRecord(player.getUniqueId());
            if (record != null) record.onWorldRemove(player, event.getWorld().getUID());
        }

        @EventHandler(priority = EventPriority.LOWEST)
        public void onWorldAdd(EntityAddToWorldEvent event) {
            // Both respawn and dimension transfer attach here, before world-switch consumers run.
            if (!(event.getEntity() instanceof Player player)) return;
            var record = findRecord(player.getUniqueId());
            if (record != null) record.updateDimensions(player, null, dimensions, scale);
        }

        @Override
        public void onPlayerScale(UUID playerId, Player player, @Nullable Connection conn, AttributeSnapshot update) {
            var session = sessions.find(playerId);
            var record = session != null && session.matches(player, conn) ? session.get(spatialKey) : null;
            if (record != null) record.onPlayerScale(player, update);
        }

        @Override
        public void onPlayerWorldReset(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            if (rec == null) return;
            chunkIndex.removePlayer(rec);
            rec.resetWorld(worldId);
            for (SpatialTrackAccess.SpatialObserver obs : internalObservers) obs.onWorldReset(playerId, worldId);
        }

        @Override
        public void onPlayerChunkSent(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId, int cx, int cz) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            if (rec == null) return;
            rec.sentChunks.put(PackedPos.packChunk(cx, cz), Boolean.TRUE);
            for (SpatialTrackAccess.SpatialObserver obs : internalObservers) obs.onChunkSent(playerId, worldId, cx, cz);
        }

        @Override
        public void onPlayerChunkForgotten(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId, int cx, int cz) {
            var session = sessions.find(playerId);
            var rec = session != null && session.matches(player, conn) ? session.get(spatialKey) : null;
            if (rec == null || !worldId.equals(rec.worldId)) return;
            rec.sentChunks.remove(PackedPos.packChunk(cx, cz));
            for (SpatialTrackAccess.SpatialObserver obs : internalObservers) obs.onChunkForgotten(playerId, worldId, cx, cz);
        }

        @Override
        public boolean tracksCoarsePosition() {
            return !internalObservers.isEmpty();
        }

        @Override
        public void onPlayerPose(
                UUID playerId, @Nullable Player player, @Nullable Connection conn,
                UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround,
                boolean hasPosition, boolean emitCoarse
        ) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            if (rec == null) return;
            double previousY = rec.updatePose(worldId, x, y, z, yaw, pitch, onGround);
            if (hasPosition || rec.indexedWorldId == null) {
                if (chunkIndex.syncPosition(rec, worldId, x, z)) scheduleChunkChange(rec);
                if (y < previousY || Double.isNaN(previousY)) notifyDescent(rec, worldId, previousY, y);
            }
            if (emitCoarse) {
                notifyCoarsePosition(playerId, worldId, x, y, z);
            }
        }

        @Override
        public void onPlayerInput(UUID playerId, @Nullable Connection conn, byte inputFlags, boolean jumpEdge) {
            var session = sessions.find(playerId);
            var rec = session != null && session.matches(null, conn) ? session.get(spatialKey) : null;
            if (rec != null && !rec.disconnected) {
                rec.updateInput(inputFlags, jumpEdge);
            }
        }

    }
}

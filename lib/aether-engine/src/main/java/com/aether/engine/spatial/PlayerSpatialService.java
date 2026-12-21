package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolIngress;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared off-main-thread player position, world, and client-loaded-chunk service backed directly by
 * {@link ProtocolIngress}'s Netty duplex observer and Moonrise's lock-free primitive-long chunk tables.
 * <p>
 * Plugins ({@code AetherPets}, {@code AetherMinions}, {@code AetherSky}, {@code AetherQuests}) and
 * {@code SceneEngine} share this single tracking instance with zero {@code PlayerMoveEvent} hooks.
 */
@HotPath
@ThreadSafe
public final class PlayerSpatialService implements AutoCloseable {

    private final ProtocolIngress ingress;
    private final ShardedEventLoopGroup loops;
    private final Map<UUID, PlayerSpatialRecord> records = new ConcurrentHashMap<>();
    private final Set<PlayerSpatialListener> publicListeners = ConcurrentHashMap.newKeySet();
    private final Set<PlayerPacketObserver> internalObservers = ConcurrentHashMap.newKeySet();
    private final PlayerPacketObserver nettyObserver = new NettyObserverBridge();
    private final SpatialTrackAccess internalAccess = new InternalAccessBridge();

    public PlayerSpatialService(ProtocolIngress ingress) {
        this.ingress = Objects.requireNonNull(ingress, "ingress");
        this.loops = ingress.eventLoops();
        EngineInternals.registerSpatial(this, this.internalAccess);
        EngineInternals.attachPacketObserver(this.ingress, this.nettyObserver);
    }

    /** Lock-free SeqLock read of the player's latest 20Hz position, head rotation, and ground state into {@code out}. */
    @HotPath
    public boolean readPose(UUID playerId, PlayerPose out) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(out, "out");
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected && rec.readPose(out);
    }

    /** Lock-free read of the player's latest world, coordinates, chunk, and pose (lazily cached per pose sequence). */
    public @Nullable PlayerSpatialSnapshot snapshot(UUID playerId) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected ? rec.readSnapshot() : null;
    }

    /** Returns whether the player's client currently holds {@code (chunkX, chunkZ)} loaded in {@code worldId}. */
    public boolean hasLoadedChunk(UUID playerId, UUID worldId, int chunkX, int chunkZ) {
        return hasLoadedChunk(playerId, worldId, PackedPos.packChunk(chunkX, chunkZ));
    }

    /** Returns whether the player's client currently holds {@code chunkKey} loaded in {@code worldId}. */
    public boolean hasLoadedChunk(UUID playerId, UUID worldId, long chunkKey) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected && rec.hasSentChunk(worldId, chunkKey);
    }

    /** Checks client chunk residency with direct Moonrise {@code sentChunks} fallback for newly attached players. */
    public boolean hasLoadedChunk(Player player, UUID worldId, long chunkKey) {
        PlayerSpatialRecord rec = records.get(player.getUniqueId());
        if (rec != null && !rec.disconnected) {
            return rec.hasSentChunk(worldId, chunkKey);
        }
        return PlayerSpatialRecord.moonriseHasSentChunk(player, worldId, chunkKey);
    }

    public boolean isTracked(UUID playerId) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected;
    }

    public int trackedPlayerCount() {
        return records.size();
    }

    /** Registers an off-main-thread spatial delta listener; closing the returned handle unregisters it. */
    public ResourceScope.Registration addListener(PlayerSpatialListener listener) {
        Objects.requireNonNull(listener, "listener");
        publicListeners.add(listener);
        return () -> publicListeners.remove(listener);
    }

    /** Seeds already-online players from Moonrise's authoritative {@code sentChunks} cache on startup/reload. */
    public void attachPlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) {
            attachOnlinePlayer(player);
        }
    }

    @Override
    public void close() {
        EngineInternals.attachPacketObserver(ingress, null);
        publicListeners.clear();
        internalObservers.clear();
        for (PlayerSpatialRecord rec : records.values()) {
            rec.disconnected = true;
            rec.sentChunks.clear();
        }
        records.clear();
    }

    private void attachOnlinePlayer(Player player) {
        UUID playerId = player.getUniqueId();
        UUID worldId = (player instanceof CraftPlayer craft) ? craft.getHandle().level().uuid : player.getWorld().getUID();
        Connection conn = (player instanceof CraftPlayer craft) ? craft.getHandle().connection.connection : null;
        PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
        rec.seedFromOnlinePlayer(player);
        PlayerSpatialSnapshot snap = rec.readSnapshot();
        if (snap != null) {
            for (PlayerPacketObserver obs : internalObservers) {
                obs.onPlayerPosition(playerId, player, conn, worldId, snap.x(), snap.y(), snap.z());
            }
            schedulePublicPosition(rec);
        }
    }

    private PlayerSpatialRecord getOrCreate(
            UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId
    ) {
        PlayerSpatialRecord rec = records.computeIfAbsent(playerId, id -> new PlayerSpatialRecord(id, player, conn, worldId));
        if (player != null) rec.player = player;
        if (conn != null) rec.connection = conn;
        if (rec.worldId == null) rec.worldId = worldId;
        return rec;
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
        public void onPlayerWorldReset(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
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
            PlayerSpatialRecord rec = records.get(playerId);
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
        public void onPlayerPosition(UUID playerId, @Nullable Player player, @Nullable Connection conn, UUID worldId, double x, double y, double z) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            rec.updatePosition(worldId, x, y, z);
            for (PlayerPacketObserver obs : internalObservers) obs.onPlayerPosition(playerId, player, conn, worldId, x, y, z);
            schedulePublicPosition(rec);
        }

        @Override
        public void onPlayerPose(
                UUID playerId, @Nullable Player player, @Nullable Connection conn,
                UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround
        ) {
            PlayerSpatialRecord rec = getOrCreate(playerId, player, conn, worldId);
            rec.updatePose(worldId, x, y, z, yaw, pitch, onGround);
        }

        @Override
        public void onPlayerDisconnected(UUID playerId) {
            PlayerSpatialRecord removed = records.remove(playerId);
            if (removed != null) {
                removed.disconnected = true;
                removed.sentChunks.clear();
            }
            for (PlayerPacketObserver obs : internalObservers) obs.onPlayerDisconnected(playerId);
            if (!publicListeners.isEmpty()) {
                loops.executeFor(playerId, () -> {
                    for (PlayerSpatialListener l : publicListeners) l.onDisconnected(playerId);
                });
            }
        }
    }

    private final class InternalAccessBridge implements SpatialTrackAccess {
        @Override public PlayerPacketObserver packetObserver() { return nettyObserver; }
        @Override public void addInternalObserver(PlayerPacketObserver o) { internalObservers.add(o); }
        @Override public void removeInternalObserver(PlayerPacketObserver o) { internalObservers.remove(o); }
        @Override public ShardedEventLoopGroup eventLoops() { return loops; }

        @Override
        public boolean hasSentChunk(UUID playerId, @Nullable Player player, UUID worldId, long chunkKey) {
            PlayerSpatialRecord rec = records.get(playerId);
            return rec != null && !rec.disconnected
                    ? rec.hasSentChunk(worldId, chunkKey)
                    : PlayerSpatialRecord.moonriseHasSentChunk(player, worldId, chunkKey);
        }

        @Override
        public double resolveX(UUID playerId, @Nullable Player fallback) {
            PlayerSpatialRecord rec = records.get(playerId);
            if (rec != null) return rec.resolveX(fallback);
            if (fallback instanceof CraftPlayer craft) {
                ServerPlayer sp = craft.getHandle();
                if (TickThread.isTickThreadFor(sp)) return sp.getX();
            }
            return Double.NaN;
        }

        @Override
        public double resolveZ(UUID playerId, @Nullable Player fallback) {
            PlayerSpatialRecord rec = records.get(playerId);
            if (rec != null) return rec.resolveZ(fallback);
            if (fallback instanceof CraftPlayer craft) {
                ServerPlayer sp = craft.getHandle();
                if (TickThread.isTickThreadFor(sp)) return sp.getZ();
            }
            return Double.NaN;
        }

        @Override
        public @Nullable UUID worldIdOf(UUID playerId) {
            PlayerSpatialRecord rec = records.get(playerId);
            return rec != null && !rec.disconnected ? rec.worldId : null;
        }

        @Override
        public @Nullable Player playerOf(UUID playerId) {
            PlayerSpatialRecord rec = records.get(playerId);
            return rec != null && !rec.disconnected ? rec.player : null;
        }

        @Override
        public @Nullable Connection connectionOf(UUID playerId) {
            PlayerSpatialRecord rec = records.get(playerId);
            return rec != null && !rec.disconnected ? rec.connection : null;
        }

        @Override
        public List<UUID> trackedPlayersInWorld(UUID worldId) {
            List<UUID> out = new ArrayList<>();
            for (PlayerSpatialRecord rec : records.values()) {
                if (!rec.disconnected && worldId.equals(rec.worldId)) out.add(rec.playerId);
            }
            return out;
        }

        @Override
        public boolean isTracked(UUID playerId) { return PlayerSpatialService.this.isTracked(playerId); }
    }
}

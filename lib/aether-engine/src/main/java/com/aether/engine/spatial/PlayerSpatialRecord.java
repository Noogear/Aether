package com.aether.engine.spatial;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Package-private lock-free per-player spatial state owned by {@link PlayerSpatialService}.
 * Coordinates and Moonrise-backed {@code sentChunks} are updated from the player's Netty EventLoop
 * and read concurrently by Folia region threads and engine shards.
 */
@ThreadSafe
final class PlayerSpatialRecord {

    final UUID playerId;
    final ConcurrentChainedLong2ObjectHashTable<Boolean> sentChunks = new ConcurrentChainedLong2ObjectHashTable<>();
    final AtomicBoolean positionNotifyPending = new AtomicBoolean(false);

    volatile @Nullable Player player;
    volatile @Nullable Connection connection;
    volatile @Nullable UUID worldId;
    volatile double x = Double.NaN;
    volatile double y = Double.NaN;
    volatile double z = Double.NaN;
    volatile @Nullable PlayerSpatialSnapshot snapshot;
    volatile boolean disconnected;

    PlayerSpatialRecord(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId) {
        this.playerId = playerId;
        this.player = player;
        this.connection = connection;
        this.worldId = worldId;
    }

    void updatePosition(UUID nextWorldId, double nextX, double nextY, double nextZ) {
        this.worldId = nextWorldId;
        this.x = nextX;
        this.y = nextY;
        this.z = nextZ;
        int cx = ((int) Math.floor(nextX)) >> 4;
        int cz = ((int) Math.floor(nextZ)) >> 4;
        this.snapshot = new PlayerSpatialSnapshot(playerId, nextWorldId, nextX, nextY, nextZ, cx, cz);
    }

    void resetWorld(UUID nextWorldId) {
        this.worldId = nextWorldId;
        this.x = Double.NaN;
        this.y = Double.NaN;
        this.z = Double.NaN;
        this.snapshot = null;
        this.sentChunks.clear();
    }

    boolean hasSentChunk(UUID expectedWorld, long chunkKey) {
        return expectedWorld.equals(this.worldId) && sentChunks.containsKey(chunkKey);
    }

    void seedFromOnlinePlayer(Player online) {
        if (online instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            updatePosition(sp.level().uuid, sp.getX(), sp.getY(), sp.getZ());
            seedFromMoonrise(sp);
            return;
        }
        var loc = online.getLocation();
        updatePosition(online.getWorld().getUID(), loc.getX(), loc.getY(), loc.getZ());
        sentChunks.put(PackedPos.packChunk(loc.getBlockX() >> 4, loc.getBlockZ() >> 4), Boolean.TRUE);
    }

    void seedFromMoonrise(ServerPlayer sp) {
        if (!ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return;
        RegionizedPlayerChunkLoader.PlayerChunkLoaderData loader = sp.moonrise$getChunkLoader();
        if (loader == null) return;
        LongOpenHashSet sent = loader.getSentChunksRaw();
        if (sent == null) return;
        LongIterator it = sent.iterator();
        while (it.hasNext()) {
            sentChunks.put(it.nextLong(), Boolean.TRUE);
        }
    }

    double resolveX(@Nullable Player fallback) {
        double cached = this.x;
        if (!Double.isNaN(cached)) return cached;
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return sp.getX();
        }
        return Double.NaN;
    }

    double resolveZ(@Nullable Player fallback) {
        double cached = this.z;
        if (!Double.isNaN(cached)) return cached;
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return sp.getZ();
        }
        return Double.NaN;
    }

    static boolean moonriseHasSentChunk(@Nullable Player player, UUID worldId, long chunkKey) {
        if (!(player instanceof CraftPlayer craft)) return false;
        ServerPlayer sp = craft.getHandle();
        if (!ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return false;
        if (!worldId.equals(sp.level().uuid)) return false;
        RegionizedPlayerChunkLoader.PlayerChunkLoaderData loader = sp.moonrise$getChunkLoader();
        return loader != null && loader.getSentChunksRaw() != null && loader.getSentChunksRaw().contains(chunkKey);
    }
}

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

import java.lang.invoke.VarHandle;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Package-private lock-free per-player spatial state owned by {@link PlayerSpatialService}.
 * Uses a single-writer SeqLock ({@code poseVersion}) so 20Hz Netty pose writes allocate zero objects
 * while cross-thread readers obtain tear-free {@link PlayerPose} samples or
 * lazily cached immutable {@link PlayerSpatialSnapshot} instances.
 */
@ThreadSafe
final class PlayerSpatialRecord {

    final UUID playerId;
    final ConcurrentChainedLong2ObjectHashTable<Boolean> sentChunks = new ConcurrentChainedLong2ObjectHashTable<>();
    final AtomicBoolean positionNotifyPending = new AtomicBoolean(false);
    private final AtomicLong poseVersion = new AtomicLong(0L);

    volatile @Nullable Player player;
    volatile @Nullable Connection connection;
    volatile @Nullable UUID worldId;
    volatile @Nullable UUID indexedWorldId;
    volatile long indexedChunkKey;
    volatile boolean hasIndexedChunk;
    private double x = Double.NaN;
    private double y = Double.NaN;
    private double z = Double.NaN;
    private float yaw;
    private float pitch;
    private boolean onGround = true;
    private byte inputFlags;
    private long jumpSeq;
    private volatile @Nullable PlayerSpatialSnapshot cachedSnapshot;
    private volatile long cachedSnapshotVersion;
    volatile boolean disconnected;

    PlayerSpatialRecord(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId) {
        this.playerId = playerId;
        this.player = player;
        this.connection = connection;
        this.worldId = worldId;
    }

    void updatePose(
            UUID nextWorldId, double nextX, double nextY, double nextZ,
            float nextYaw, float nextPitch, boolean nextOnGround
    ) {
        long base = poseVersion.getPlain();
        poseVersion.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        this.worldId = nextWorldId;
        this.x = nextX;
        this.y = nextY;
        this.z = nextZ;
        this.yaw = nextYaw;
        this.pitch = nextPitch;
        this.onGround = nextOnGround;
        poseVersion.setRelease(base + 2L);
    }

    void updatePosition(UUID nextWorldId, double nextX, double nextY, double nextZ) {
        updatePose(nextWorldId, nextX, nextY, nextZ, this.yaw, this.pitch, this.onGround);
    }

    void updateInput(byte nextInputFlags, boolean jumpEdge) {
        long base = poseVersion.getPlain();
        poseVersion.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        this.inputFlags = nextInputFlags;
        if (jumpEdge) this.jumpSeq++;
        poseVersion.setRelease(base + 2L);
    }

    void resetWorld(UUID nextWorldId) {
        long base = poseVersion.getPlain();
        poseVersion.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        this.worldId = nextWorldId;
        this.x = Double.NaN;
        this.y = Double.NaN;
        this.z = Double.NaN;
        this.inputFlags = 0;
        this.cachedSnapshot = null;
        this.cachedSnapshotVersion = 0L;
        poseVersion.setRelease(base + 2L);
        this.sentChunks.clear();
    }

    boolean readPose(PlayerPose out) {
        for (int attempt = 0; attempt < 6; attempt++) {
            long v1 = poseVersion.getAcquire();
            if ((v1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            if (v1 == 0L || disconnected) return false;
            UUID wid = this.worldId;
            double rx = this.x, ry = this.y, rz = this.z;
            float ryaw = this.yaw, rpitch = this.pitch;
            boolean rg = this.onGround;
            byte rflags = this.inputFlags;
            long rjump = this.jumpSeq;
            VarHandle.loadLoadFence();
            if (poseVersion.getAcquire() == v1) {
                if (disconnected || wid == null || Double.isNaN(rx)) return false;
                out.assign(playerId, wid, rx, ry, rz, ryaw, rpitch, rg, rflags, rjump, v1);
                return true;
            }
        }
        PlayerSpatialSnapshot fallback = this.cachedSnapshot;
        if (disconnected || fallback == null) return false;
        out.assign(fallback.playerId(), fallback.worldId(), fallback.x(), fallback.y(), fallback.z(),
                fallback.yaw(), fallback.pitch(), fallback.onGround(), this.inputFlags, this.jumpSeq, this.cachedSnapshotVersion);
        return true;
    }

    @Nullable PlayerSpatialSnapshot readSnapshot() {
        long ver = poseVersion.getAcquire();
        if (ver == 0L || disconnected) return null;
        if ((ver & 1L) == 0L && ver == this.cachedSnapshotVersion) {
            PlayerSpatialSnapshot hit = this.cachedSnapshot;
            if (hit != null) return hit;
        }
        PlayerPose tmp = new PlayerPose();
        if (!readPose(tmp)) return null;
        PlayerSpatialSnapshot built = new PlayerSpatialSnapshot(
                playerId, tmp.worldId(), tmp.x(), tmp.y(), tmp.z(), tmp.yaw(), tmp.pitch(), tmp.onGround()
        );
        this.cachedSnapshot = built;
        this.cachedSnapshotVersion = tmp.poseSeq();
        return built;
    }

    boolean hasSentChunk(UUID expectedWorld, long chunkKey) {
        return expectedWorld.equals(this.worldId) && sentChunks.containsKey(chunkKey);
    }

    void seedFromOnlinePlayer(Player online) {
        boolean alreadyLive = poseVersion.getAcquire() != 0L;
        if (online instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (!alreadyLive) {
                updatePose(sp.level().uuid, sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), sp.onGround());
            }
            seedFromMoonrise(sp);
            return;
        }
        var loc = online.getLocation();
        if (!alreadyLive) {
            updatePose(online.getWorld().getUID(), loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch(), true);
        }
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

    double distanceSquared3D(double cx, double cy, double cz) {
        if (disconnected) return Double.NaN;
        for (int attempt = 0; attempt < 4; attempt++) {
            long v1 = poseVersion.getAcquire();
            if (v1 == 0L) return Double.NaN;
            if ((v1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            double rx = this.x;
            double ry = this.y;
            double rz = this.z;
            VarHandle.loadLoadFence();
            if (poseVersion.getAcquire() == v1) {
                if (Double.isNaN(rx)) return Double.NaN;
                double dx = rx - cx;
                double dy = ry - cy;
                double dz = rz - cz;
                return dx * dx + dy * dy + dz * dz;
            }
        }
        PlayerSpatialSnapshot snap = this.cachedSnapshot;
        return snap != null ? snap.distanceSquared3D(cx, cy, cz) : Double.NaN;
    }

    double distanceSquared2D(double cx, double cz, @Nullable Player fallback) {
        if (disconnected) return Double.NaN;
        for (int attempt = 0; attempt < 4; attempt++) {
            long v1 = poseVersion.getAcquire();
            if (v1 == 0L) break;
            if ((v1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            double rx = this.x, rz = this.z;
            VarHandle.loadLoadFence();
            if (poseVersion.getAcquire() == v1) {
                if (Double.isNaN(rx) || Double.isNaN(rz)) return Double.NaN;
                double dx = rx - cx, dz = rz - cz;
                return dx * dx + dz * dz;
            }
        }
        PlayerSpatialSnapshot snap = this.cachedSnapshot;
        if (snap != null) {
            double dx = snap.x() - cx, dz = snap.z() - cz;
            return dx * dx + dz * dz;
        }
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) {
                double dx = sp.getX() - cx, dz = sp.getZ() - cz;
                return dx * dx + dz * dz;
            }
        }
        return Double.NaN;
    }

    double resolveX(@Nullable Player fallback) {
        return resolveAxis(0, fallback);
    }

    double resolveY(@Nullable Player fallback) {
        return resolveAxis(1, fallback);
    }

    double resolveZ(@Nullable Player fallback) {
        return resolveAxis(2, fallback);
    }

    private double resolveAxis(int axis, @Nullable Player fallback) {
        for (int attempt = 0; attempt < 4; attempt++) {
            long v1 = poseVersion.getAcquire();
            if (v1 == 0L) break;
            if ((v1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            double val = pickAxis(axis, this.x, this.y, this.z);
            VarHandle.loadLoadFence();
            if (poseVersion.getAcquire() == v1) return val;
        }
        PlayerSpatialSnapshot snap = this.cachedSnapshot;
        if (snap != null) return pickAxis(axis, snap.x(), snap.y(), snap.z());
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) {
                return pickAxis(axis, sp.getX(), sp.getY(), sp.getZ());
            }
        }
        return Double.NaN;
    }

    private static double pickAxis(int axis, double vx, double vy, double vz) {
        return axis == 0 ? vx : (axis == 1 ? vy : vz);
    }

    static double resolveX(@Nullable PlayerSpatialRecord rec, @Nullable Player fallback) {
        if (rec != null) return rec.resolveX(fallback);
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return sp.getX();
        }
        return Double.NaN;
    }

    static double resolveY(@Nullable PlayerSpatialRecord rec, @Nullable Player fallback) {
        if (rec != null) return rec.resolveY(fallback);
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return sp.getY();
        }
        return Double.NaN;
    }

    static double resolveZ(@Nullable PlayerSpatialRecord rec, @Nullable Player fallback) {
        if (rec != null) return rec.resolveZ(fallback);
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

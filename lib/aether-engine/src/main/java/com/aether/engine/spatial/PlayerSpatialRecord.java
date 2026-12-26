package com.aether.engine.spatial;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Pose;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.VarHandle;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToDoubleBiFunction;
import java.util.function.ToDoubleFunction;

/**
 * Per-session spatial state with lock-free pose reads and writes.
 * Uses a single-writer SeqLock ({@code poseVersion}) so 20Hz Netty pose writes allocate zero objects
 * while cross-thread readers obtain tear-free {@link PlayerPose} samples or
 * lazily cached immutable {@link PlayerSpatialSnapshot} instances.
 */
@ThreadSafe
final class PlayerSpatialRecord {

    final UUID playerId;
    final ConcurrentChainedLong2ObjectHashTable<Boolean> sentChunks = new ConcurrentChainedLong2ObjectHashTable<>();
    final Refresh positionRefresh = new Refresh();
    private final AtomicLong poseVersion = new AtomicLong(0L);

    volatile @Nullable Player player;
    volatile @Nullable Connection connection;
    volatile UUID worldId;
    volatile @Nullable UUID indexedWorldId;
    volatile long indexedChunkKey;
    private double x = Double.NaN;
    private double y = Double.NaN;
    private double z = Double.NaN;
    private float yaw;
    private float pitch;
    private boolean onGround = true;
    private byte inputFlags;
    private long jumpSeq;
    private volatile @Nullable PlayerSpatialSnapshot cachedSnapshot;
    volatile boolean disconnected;

    // The region owns the sample. Only packet updates advance the live pose sequence.
    private volatile double eyeHeight = Double.NaN;
    private volatile @Nullable Refresh scaleRefresh;
    private int eyeReaders;
    private volatile int eyeGeneration;
    private volatile float sampledScale = Float.NaN;

    PlayerSpatialRecord(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId) {
        this.playerId = playerId;
        this.player = player;
        this.connection = connection;
        this.worldId = worldId;
    }

    synchronized double acquireEyeHeight(Player owner, ToDoubleFunction<Player> scale) {
        if (disconnected || player != owner) throw new IllegalStateException("Detached spatial record");
        if (Double.isNaN(eyeHeight)) {
            double height = owner.getEyeHeight();
            sampledScale = (float) scale.applyAsDouble(owner);
            eyeHeight = height;
            if (scaleRefresh == null) scaleRefresh = new Refresh();
        }
        eyeReaders++;
        return eyeHeight;
    }

    synchronized void releaseEyeHeight() {
        if (--eyeReaders == 0) clearEyeHeight();
    }

    synchronized void clearEyeHeight() {
        var refresh = scaleRefresh;
        scaleRefresh = null;
        if (refresh != null) refresh.cancel();
        eyeHeight = Double.NaN;
        sampledScale = Float.NaN;
    }

    void onWorldAdd(Player owner, ToDoubleFunction<Player> scale) {
        Refresh refresh;
        synchronized (this) {
            if (eyeReaders == 0 || disconnected || player != owner) return;
            clearEyeHeight();
            refresh = new Refresh();
            scaleRefresh = refresh;
        }
        publishDimensions(refresh, eyeGeneration, owner.getEyeHeight(), (float) scale.applyAsDouble(owner), false);
    }

    void onPoseChange(Player owner, org.bukkit.entity.Pose pose,
                      ToDoubleBiFunction<Player, Pose> resolve, ToDoubleFunction<Player> scale) {
        var refresh = scaleRefresh;
        if (refresh == null || player != owner || disconnected) return;
        int generation = eyeGeneration;
        double height = resolve.applyAsDouble(owner, EngineInternals.toNmsPose(pose));
        publishDimensions(refresh, generation, height, (float) scale.applyAsDouble(owner), true);
    }

    private synchronized void publishDimensions(Refresh refresh, int generation, double height, float scale, boolean poseChanged) {
        if (scaleRefresh != refresh || generation != eyeGeneration) return;
        if (poseChanged) {
            // The native pose calculation already includes the current scale.
            refresh.cancel();
            eyeGeneration++;
        }
        sampledScale = scale;
        eyeHeight = height;
    }

    void onScaleChanged(AetherScheduler scheduler, Player owner, float unmodifiedScale, ToDoubleFunction<Player> scale) {
        var refresh = scaleRefresh;
        // Respawn and transfers resend all attributes. A modified scale always needs the native value.
        if (refresh == null || player != owner || unmodifiedScale == sampledScale || refresh.pending()) return;
        try {
            refresh.submit((run, retired) -> scheduler.runOnEntity(owner, run, retired), () -> {
                int generation = eyeGeneration;
                if (disconnected || scaleRefresh != refresh || player != owner || !owner.isOnline()) return;
                publishDimensions(refresh, generation, owner.getEyeHeight(), (float) scale.applyAsDouble(owner), false);
            });
        } catch (RejectedExecutionException | IllegalPluginAccessException | IllegalStateException rejected) {
            org.slf4j.LoggerFactory.getLogger(PlayerSpatialRecord.class)
                    .warn("Eye height refresh rejected for {}", playerId, rejected);
        }
    }

    void updatePose(
            UUID nextWorldId, double nextX, double nextY, double nextZ,
            float nextYaw, float nextPitch, boolean nextOnGround
    ) {
        long base = poseVersion.getPlain();
        poseVersion.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        if (worldId != nextWorldId) worldId = nextWorldId;
        this.x = nextX;
        this.y = nextY;
        this.z = nextZ;
        this.yaw = nextYaw;
        this.pitch = nextPitch;
        this.onGround = nextOnGround;
        poseVersion.setRelease(base + 2L);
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
        // A client reset can arrive after world attachment, or just refresh a player profile.
        long base = poseVersion.getPlain();
        poseVersion.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        this.worldId = nextWorldId;
        this.x = Double.NaN;
        this.y = Double.NaN;
        this.z = Double.NaN;
        this.inputFlags = 0;
        this.cachedSnapshot = null;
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
            double height = eyeHeight;
            VarHandle.loadLoadFence();
            if (poseVersion.getAcquire() == v1) {
                if (disconnected || Double.isNaN(rx)) return false;
                out.assign(playerId, wid, rx, ry, rz, ryaw, rpitch, rg, rflags, rjump, v1, height);
                return true;
            }
        }
        PlayerSpatialSnapshot fallback = this.cachedSnapshot;
        if (disconnected || fallback == null || !worldId.equals(fallback.worldId())) return false;
        out.assign(fallback.playerId(), fallback.worldId(), fallback.x(), fallback.y(), fallback.z(),
                fallback.yaw(), fallback.pitch(), fallback.onGround(), fallback.inputFlags(), fallback.jumpSeq(), fallback.poseSeq(), eyeHeight);
        return true;
    }

    @Nullable PlayerSpatialSnapshot readSnapshot() {
        long ver = poseVersion.getAcquire();
        if (ver == 0L || disconnected) return null;
        PlayerSpatialSnapshot hit = cachedSnapshot;
        if (hit != null && hit.poseSeq() == ver && Double.compare(hit.eyeHeight(), eyeHeight) == 0) return hit;
        PlayerPose tmp = new PlayerPose();
        if (!readPose(tmp)) return null;
        PlayerSpatialSnapshot built = new PlayerSpatialSnapshot(
                playerId, tmp.worldId(), tmp.x(), tmp.y(), tmp.z(), tmp.yaw(), tmp.pitch(), tmp.onGround(),
                tmp.inputFlags(), tmp.jumpSeq(), tmp.poseSeq(), tmp.eyeHeight()
        );
        if (built.poseSeq() == poseVersion.getAcquire()) cachedSnapshot = built;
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
        return resolveXZ(true, fallback);
    }

    double resolveZ(@Nullable Player fallback) {
        return resolveXZ(false, fallback);
    }

    private double resolveXZ(boolean wantX, @Nullable Player fallback) {
        for (int attempt = 0; attempt < 4; attempt++) {
            long v1 = poseVersion.getAcquire();
            if (v1 == 0L) break;
            if ((v1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            double val = wantX ? this.x : this.z;
            VarHandle.loadLoadFence();
            if (poseVersion.getAcquire() == v1) return val;
        }
        PlayerSpatialSnapshot snap = this.cachedSnapshot;
        if (snap != null) return wantX ? snap.x() : snap.z();
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) {
                return wantX ? sp.getX() : sp.getZ();
            }
        }
        return Double.NaN;
    }

    static double resolveX(@Nullable PlayerSpatialRecord rec, @Nullable Player fallback) {
        if (rec != null) return rec.resolveX(fallback);
        if (fallback instanceof CraftPlayer craft) {
            ServerPlayer sp = craft.getHandle();
            if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(sp)) return sp.getX();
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

package com.aether.engine.spatial;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket.AttributeSnapshot;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.VarHandle;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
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
    final Refresh chunkRefresh = new Refresh();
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

    // The monitor orders observation and commit. Only the resulting height crosses into lock-free pose reads.
    private volatile double eyeHeight = Double.NaN;
    private int pendingResets;
    private int eyeReaders;
    private boolean removed;
    private @Nullable EntityDimensions dimensions;
    private float scale;
    private long eyeSequence;
    private long dimensionsAt;
    private long scaleAt;

    PlayerSpatialRecord(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId) {
        this.playerId = playerId;
        this.player = player;
        this.connection = connection;
        this.worldId = worldId;
    }

    synchronized double acquireEyeHeight(Player owner, BiFunction<Player, @Nullable Pose, EntityDimensions> resolve,
                                         ToDoubleFunction<Player> readScale) {
        if (disconnected || removed || player != owner) throw new IllegalStateException("Detached spatial record");
        if (dimensions == null) {
            publishDimensions(++eyeSequence, resolve.apply(owner, null), (float) readScale.applyAsDouble(owner));
        }
        eyeReaders++;
        // A new consumer may spawn before the client has discarded its old coordinates.
        return pendingResets == 0 ? eyeHeight : dimensions.scale(scale).eyeHeight();
    }

    synchronized void releaseEyeHeight() {
        if (--eyeReaders == 0) clearEyeHeight();
    }

    synchronized void clearEyeHeight() {
        dimensionsAt = scaleAt = ++eyeSequence;
        dimensions = null;
        eyeHeight = Double.NaN;
    }

    synchronized void onWorldRemove(Player owner, UUID previousWorld) {
        if (player != owner || disconnected || removed) return;
        removed = true;
        // Dimension changes can send the reset before removal. Respawns send it afterwards.
        if (pendingResets > 0 || previousWorld.equals(worldId)) pendingResets++;
        clearEyeHeight();
    }

    void updateDimensions(Player owner, org.bukkit.entity.@Nullable Pose target,
                          BiFunction<Player, @Nullable Pose, EntityDimensions> resolve, ToDoubleFunction<Player> readScale) {
        long order;
        synchronized (this) {
            if (player != owner || disconnected) return;
            if (target == null) {
                removed = false;
                clearEyeHeight();
            }
            if (removed || eyeReaders == 0) return;
            order = ++eyeSequence;
        }
        var next = resolve.apply(owner, target == null ? null : EngineInternals.toNmsPose(target));
        publishDimensions(order, next, (float) readScale.applyAsDouble(owner));
    }

    private synchronized void publishDimensions(long order, EntityDimensions next, float sampledScale) {
        if (order <= dimensionsAt) return;
        dimensionsAt = order;
        dimensions = next;
        // A packet observed during the entity read owns only the scale, never the pose.
        if (order > scaleAt) {
            scaleAt = order;
            scale = sampledScale;
        }
        publishEyeHeight();
    }

    void onPlayerScale(Player owner, AttributeSnapshot update) {
        long order;
        synchronized (this) {
            if (eyeReaders == 0 || removed || pendingResets != 0 || player != owner || disconnected) return;
            order = ++eyeSequence;
        }
        float next;
        try {
            next = packetScale(update);
        } catch (IllegalArgumentException malformed) {
            org.slf4j.LoggerFactory.getLogger(PlayerSpatialRecord.class)
                    .warn("Invalid scale modifiers for {}", playerId, malformed);
            return;
        }
        synchronized (this) {
            if (order <= scaleAt) return;
            scaleAt = order;
            if (scale == next) return;
            scale = next;
            publishEyeHeight();
        }
    }

    private static float packetScale(AttributeSnapshot update) {
        if (update.modifiers().isEmpty()) return (float) update.attribute().value().sanitizeValue(update.base());
        var attribute = new AttributeInstance(update.attribute(), ignored -> {});
        attribute.setBaseValue(update.base());
        for (var modifier : update.modifiers()) attribute.addTransientModifier(modifier);
        return (float) attribute.getValue();
    }

    private void publishEyeHeight() {
        eyeHeight = dimensions != null && pendingResets == 0 ? dimensions.scale(scale).eyeHeight() : Double.NaN;
    }

    double updatePose(
            UUID nextWorldId, double nextX, double nextY, double nextZ,
            float nextYaw, float nextPitch, boolean nextOnGround
    ) {
        long base = poseVersion.getPlain();
        poseVersion.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        double previousY = y;
        UUID previousWorld = worldId;
        if (previousWorld != nextWorldId) {
            if (!previousWorld.equals(nextWorldId)) previousY = Double.NaN;
            worldId = nextWorldId;
        }
        this.x = nextX;
        this.y = nextY;
        this.z = nextZ;
        this.yaw = nextYaw;
        this.pitch = nextPitch;
        this.onGround = nextOnGround;
        poseVersion.setRelease(base + 2L);
        return previousY;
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
        this.x = Double.NaN;
        this.y = Double.NaN;
        this.z = Double.NaN;
        this.inputFlags = 0;
        this.cachedSnapshot = null;
        synchronized (this) {
            this.worldId = nextWorldId;
            if (pendingResets > 0) {
                pendingResets--;
                if (pendingResets == 0) publishEyeHeight();
            }
        }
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
        return readCachedPose(out);
    }

    private boolean readCachedPose(PlayerPose out) {
        PlayerSpatialSnapshot fallback = cachedSnapshot;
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

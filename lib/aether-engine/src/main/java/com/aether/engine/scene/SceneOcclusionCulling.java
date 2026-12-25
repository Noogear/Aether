package com.aether.engine.scene;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.spatial.ChunkColumnProbe;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.StampedLock;

/**
 * Bounded 3D Amanatides-Woo DDA ray-occlusion detector backed by per-section 64-long (512-byte)
 * solid block bitmaps sampled lazily via {@link ChunkColumnProbe} on owning region tick threads.
 */
@HotPath
@ThreadSafe
public final class SceneOcclusionCulling {

    /** Eye height offset added to a player's foot Y coordinate when casting sight rays. */
    public static final double PLAYER_EYE_HEIGHT = 1.62D;
    /** Default upper bound on traversed block steps per visibility ray. */
    public static final int DEFAULT_MAX_STEPS = 96;
    private static final int BITMAP_LONGS = 64;

    /** Callback reporting whether block coordinate {@code (blockX, blockY, blockZ)} fully occludes vision. */
    @FunctionalInterface
    public interface BlockOpacityProbe {
        /** Returns {@code true} when the block at the given integer coordinates blocks line of sight. */
        boolean isOpaque(int blockX, int blockY, int blockZ);
    }

    private static final class SectionBitmapStore {
        private final Long2ObjectOpenHashMap<long[]> sections = new Long2ObjectOpenHashMap<>();
        private final StampedLock lock = new StampedLock();

        long @Nullable [] get(long sectionKey) {
            long stamp = lock.readLock();
            try {
                return sections.get(sectionKey);
            } finally {
                lock.unlockRead(stamp);
            }
        }

        void put(long sectionKey, long[] bitmap) {
            long stamp = lock.writeLock();
            try {
                sections.put(sectionKey, bitmap);
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        void remove(long sectionKey) {
            long stamp = lock.writeLock();
            try {
                sections.remove(sectionKey);
            } finally {
                lock.unlockWrite(stamp);
            }
        }
    }

    private final ConcurrentHashMap<UUID, SectionBitmapStore> worldCaches = new ConcurrentHashMap<>();
    private final int maxSteps;

    public SceneOcclusionCulling() {
        this(DEFAULT_MAX_STEPS);
    }

    public SceneOcclusionCulling(int maxSteps) {
        if (maxSteps <= 0) {
            throw new IllegalArgumentException("maxSteps must be positive: " + maxSteps);
        }
        this.maxSteps = maxSteps;
    }

    public int maxSteps() {
        return maxSteps;
    }

    /** Stores or replaces the 64-long (or empty) full-cube occlusion bitmap for a 16x16x16 section. */
    public void updateSectionBitmap(UUID worldId, int sectionX, int sectionY, int sectionZ, long[] bits64) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(bits64, "bits64");
        if (bits64.length != 0 && bits64.length != BITMAP_LONGS) {
            throw new IllegalArgumentException("Expected empty or 64-long section bitmap, got " + bits64.length);
        }
        long[] stored = bits64.length == 0 ? ChunkColumnProbe.EMPTY_SECTION_BITMAP : bits64.clone();
        long key = PackedPos.packSection(sectionX, sectionY, sectionZ);
        worldCaches.computeIfAbsent(worldId, ignored -> new SectionBitmapStore()).put(key, stored);
    }

    /** Evicts a cached section bitmap after block edits. */
    public void invalidateSection(UUID worldId, int sectionX, int sectionY, int sectionZ) {
        SectionBitmapStore store = worldCaches.get(Objects.requireNonNull(worldId, "worldId"));
        if (store != null) {
            store.remove(PackedPos.packSection(sectionX, sectionY, sectionZ));
        }
    }

    /** Evicts all cached section bitmaps for {@code worldId}. */
    public void invalidateWorld(UUID worldId) {
        worldCaches.remove(Objects.requireNonNull(worldId, "worldId"));
    }

    public void clear() {
        worldCaches.clear();
    }

    /**
     * Tests line-of-sight occlusion from {@code (eyeX, eyeY, eyeZ)} to {@code (targetX, targetY, targetZ)}.
     * Uncached sections sampled off the owning region tick thread conservatively report unoccluded.
     */
    @HotPath
    public boolean isOccluded(
            World world, double eyeX, double eyeY, double eyeZ, double targetX, double targetY, double targetZ
    ) {
        Objects.requireNonNull(world, "world");
        UUID worldId = world.getUID();
        return traceWithCache(world, worldId, worldCaches.get(worldId), eyeX, eyeY, eyeZ, targetX, targetY, targetZ);
    }

    /** Pure 3D Amanatides-Woo DDA ray test skipping both start and end block cells. */
    @HotPath
    public static boolean isOccluded(
            double startX, double startY, double startZ,
            double endX, double endY, double endZ,
            int maxSteps, BlockOpacityProbe probe
    ) {
        Objects.requireNonNull(probe, "probe");
        int bx = floor(startX), by = floor(startY), bz = floor(startZ);
        int endBx = floor(endX), endBy = floor(endY), endBz = floor(endZ);
        if (maxSteps <= 0 || sameCell(bx, by, bz, endBx, endBy, endBz)) return false;
        double dx = endX - startX, dy = endY - startY, dz = endZ - startZ;
        int sx = sign(dx), sy = sign(dy), sz = sign(dz);
        double tMaxX = initialTMax(startX, bx, dx, sx), tMaxY = initialTMax(startY, by, dy, sy), tMaxZ = initialTMax(startZ, bz, dz, sz);
        double tDX = tDelta(dx, sx), tDY = tDelta(dy, sy), tDZ = tDelta(dz, sz);
        for (int step = 0; step < maxSteps; step++) {
            int axis = nextAxis(tMaxX, tMaxY, tMaxZ);
            if (axis == 0) {
                bx += sx;
                tMaxX += tDX;
            } else if (axis == 1) {
                by += sy;
                tMaxY += tDY;
            } else {
                bz += sz;
                tMaxZ += tDZ;
            }
            if (sameCell(bx, by, bz, endBx, endBy, endBz)) return false;
            if (probe.isOpaque(bx, by, bz)) return true;
        }
        return false;
    }

    private boolean traceWithCache(
            World world, UUID worldId, @Nullable SectionBitmapStore store,
            double startX, double startY, double startZ, double endX, double endY, double endZ
    ) {
        int bx = floor(startX), by = floor(startY), bz = floor(startZ);
        int endBx = floor(endX), endBy = floor(endY), endBz = floor(endZ);
        if (sameCell(bx, by, bz, endBx, endBy, endBz)) return false;
        double dx = endX - startX, dy = endY - startY, dz = endZ - startZ;
        int sx = sign(dx), sy = sign(dy), sz = sign(dz);
        double tMaxX = initialTMax(startX, bx, dx, sx), tMaxY = initialTMax(startY, by, dy, sy), tMaxZ = initialTMax(startZ, bz, dz, sz);
        double tDX = tDelta(dx, sx), tDY = tDelta(dy, sy), tDZ = tDelta(dz, sz);
        long cachedKey = Long.MIN_VALUE;
        long[] cachedBits = null;
        for (int step = 0; step < maxSteps; step++) {
            int axis = nextAxis(tMaxX, tMaxY, tMaxZ);
            if (axis == 0) {
                bx += sx;
                tMaxX += tDX;
            } else if (axis == 1) {
                by += sy;
                tMaxY += tDY;
            } else {
                bz += sz;
                tMaxZ += tDZ;
            }
            if (sameCell(bx, by, bz, endBx, endBy, endBz)) return false;
            long key = PackedPos.packSection(bx >> 4, by >> 4, bz >> 4);
            if (key != cachedKey) {
                cachedKey = key;
                cachedBits = lookupOrCapture(world, worldId, store, bx >> 4, by >> 4, bz >> 4, key);
                if (store == null && cachedBits != null) store = worldCaches.get(worldId);
            }
            if (testBitmap(cachedBits, bx, by, bz)) return true;
        }
        return false;
    }

    private long @Nullable [] lookupOrCapture(
            World world, UUID worldId, @Nullable SectionBitmapStore store,
            int sx, int sy, int sz, long sectionKey
    ) {
        if (store != null) {
            long[] hit = store.get(sectionKey);
            if (hit != null) {
                return hit;
            }
        }
        long[] captured = ChunkColumnProbe.captureSectionOcclusionBitmap(world, sx, sz, sy);
        if (captured != null) {
            SectionBitmapStore target = store != null
                    ? store
                    : worldCaches.computeIfAbsent(worldId, ignored -> new SectionBitmapStore());
            target.put(sectionKey, captured);
        }
        return captured;
    }

    private static boolean testBitmap(long @Nullable [] bitmap, int bx, int by, int bz) {
        if (bitmap == null || bitmap.length == 0) {
            return false;
        }
        int bitIdx = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
        return (bitmap[bitIdx >>> 6] & (1L << (bitIdx & 63))) != 0L;
    }

    private static boolean sameCell(int x1, int y1, int z1, int x2, int y2, int z2) {
        return x1 == x2 && y1 == y2 && z1 == z2;
    }

    private static int sign(double delta) {
        return delta > 0.0 ? 1 : (delta < 0.0 ? -1 : 0);
    }

    private static int nextAxis(double tx, double ty, double tz) {
        if (tx <= ty && tx <= tz) {
            return 0;
        }
        return ty <= tz ? 1 : 2;
    }

    private static double tDelta(double delta, int step) {
        return step == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / delta);
    }

    private static double initialTMax(double start, int block, double delta, int step) {
        if (step == 0) {
            return Double.POSITIVE_INFINITY;
        }
        double boundary = step > 0 ? (block + 1.0) : block;
        return Math.abs((boundary - start) / delta);
    }

    private static int floor(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }
}

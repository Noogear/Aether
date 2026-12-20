package com.aether.core.spatial;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;

/**
 * Zero-allocation primitive coordinate packing binary-compatible with Mojang {@code BlockPos#asLong()}
 * (26-bit X, 12-bit Y, 26-bit Z) and Moonrise {@code CoordinateUtils#getChunkKey(int, int)}.
 */
@HotPath
@ZeroAlloc
public final class PackedPos {

    private static final int PACKED_HORIZONTAL_LENGTH = 26;
    private static final int PACKED_Y_LENGTH = 12;
    private static final long PACKED_X_MASK = (1L << PACKED_HORIZONTAL_LENGTH) - 1L;
    private static final long PACKED_Y_MASK = (1L << PACKED_Y_LENGTH) - 1L;
    private static final long PACKED_Z_MASK = (1L << PACKED_HORIZONTAL_LENGTH) - 1L;
    private static final int Z_OFFSET = PACKED_Y_LENGTH;
    private static final int X_OFFSET = PACKED_Y_LENGTH + PACKED_HORIZONTAL_LENGTH;

    private PackedPos() {}

    public static long packBlock(int x, int y, int z) {
        return (((long) x & PACKED_X_MASK) << X_OFFSET)
                | ((long) y & PACKED_Y_MASK)
                | (((long) z & PACKED_Z_MASK) << Z_OFFSET);
    }

    public static int blockX(long packed) {
        return (int) (packed >> X_OFFSET);
    }

    public static int blockY(long packed) {
        return (int) ((packed << (64 - PACKED_Y_LENGTH)) >> (64 - PACKED_Y_LENGTH));
    }

    public static int blockZ(long packed) {
        return (int) ((packed << (64 - Z_OFFSET - PACKED_HORIZONTAL_LENGTH)) >> (64 - PACKED_HORIZONTAL_LENGTH));
    }

    public static long packChunk(int chunkX, int chunkZ) {
        return ((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL);
    }

    public static long packChunkFromBlock(int blockX, int blockZ) {
        return packChunk(blockX >> 4, blockZ >> 4);
    }

    public static int chunkX(long chunkKey) {
        return (int) chunkKey;
    }

    public static int chunkZ(long chunkKey) {
        return (int) (chunkKey >>> 32);
    }

    public static long packSection(int sectionX, int sectionY, int sectionZ) {
        return (((long) sectionX & 0x3FFFFFL) << 42)
                | ((long) sectionY & 0xFFFFFL)
                | (((long) sectionZ & 0x3FFFFFL) << 20);
    }

    public static int sectionX(long sectionKey) {
        return (int) (sectionKey >> 42);
    }

    public static int sectionY(long sectionKey) {
        return (int) ((sectionKey << 44) >> 44);
    }

    public static int sectionZ(long sectionKey) {
        return (int) ((sectionKey << 22) >> 42);
    }
}

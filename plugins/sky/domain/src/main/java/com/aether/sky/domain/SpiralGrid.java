package com.aether.sky.domain;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.spatial.PackedPos;

/** Maps spiral slots and aligned chunks to signed grid coordinates. */
@ThreadSafe
public record SpiralGrid(int spacing, int maximum) {
    public SpiralGrid {
        if (maximum < 1 || spacing < maximum || spacing > 8192) throw new IllegalArgumentException("Invalid grid dimensions");
    }

    public long slot(long index) {
        if (index < 0 || index > 16_000_000_000_000L) throw new IllegalArgumentException("Invalid slot");
        if (index == 0) return PackedPos.packChunk(0, 0);
        int r = (int) ((isqrt(index) + 1) >>> 1);
        if ((long) (r + 1) * spacing * 16 > 29_999_984L) throw new IllegalStateException("World limit reached");
        int side = 2 * r;
        int delta = (int) ((long) (side + 1) * (side + 1) - 1 - index);
        return switch (delta / side) {
            case 0 -> PackedPos.packChunk(r - delta, -r);
            case 1 -> PackedPos.packChunk(-r, delta - 3 * r);
            case 2 -> PackedPos.packChunk(delta - 5 * r, r);
            default -> PackedPos.packChunk(r, 7 * r - delta);
        };
    }

    /** Computes the spiral slot index corresponding to signed grid coordinates {@code (gx, gz)}. */
    @ZeroAlloc
    public long indexOf(int gx, int gz) {
        if (gx == 0 && gz == 0) return 0L;
        long r = Math.max(Math.abs((long) gx), Math.abs((long) gz));
        long side = 2L * r;
        long max = (side + 1) * (side + 1) - 1;
        long delta;
        if (gz == -r && gx > -r) delta = r - gx;
        else if (gx == -r) delta = side + (gz + r);
        else if (gz == r) delta = side * 2 + (gx + r);
        else delta = side * 3 + (r - gz);
        return max - delta;
    }

    @HotPath
    @ZeroAlloc
    public long cell(int chunkX, int chunkZ) {
        return PackedPos.packChunk(Math.floorDiv(chunkX + spacing / 2, spacing),
                Math.floorDiv(chunkZ + spacing / 2, spacing));
    }

    public int checkedSize(int chunks) {
        if (chunks < 1 || chunks > maximum) throw new IllegalArgumentException("Size outside grid cell");
        return chunks;
    }

    private static long isqrt(long n) {
        long x = (long) Math.sqrt(n);
        while ((x + 1) * (x + 1) <= n) x++;
        while (x * x > n) x--;
        return x;
    }
}

package com.aether.sky.api;

import com.aether.gameplay.protection.RegionIdentity;

import java.util.UUID;

/** Lightweight active-island directory entry shared by the core and optional features. */
public record Island(UUID id, UUID owner, String name, Area area, String blueprint, boolean locked, long version) {
    /** Inclusive chunk-aligned bounds, common to all dimensions of the active profile. */
    public record Area(int gridX, int gridZ, int spacing, int sizeChunks, int maxSizeChunks, int baseY) {
        public Area {
            if (sizeChunks < 1 || sizeChunks > maxSizeChunks || maxSizeChunks > spacing) {
                throw new IllegalArgumentException("Invalid island bounds");
            }
        }
        public int minX() { return (gridX * spacing - sizeChunks / 2) << 4; }
        public int minZ() { return (gridZ * spacing - sizeChunks / 2) << 4; }
        public int diameter() { return sizeChunks << 4; }
        public int maxX() { return minX() + diameter() - 1; }
        public int maxZ() { return minZ() + diameter() - 1; }
        public int anchorX() { return (gridX * spacing << 4) + 8; }
        public int anchorZ() { return (gridZ * spacing << 4) + 8; }
        public boolean contains(int x, int z) {
            return Integer.compareUnsigned(x - minX(), diameter()) < 0 && Integer.compareUnsigned(z - minZ(), diameter()) < 0;
        }
        public Area resize(int size) { return new Area(gridX, gridZ, spacing, size, maxSizeChunks, baseY); }
    }

    public RegionIdentity region() { return new RegionIdentity("island", id.toString(), owner); }
}

package com.aether.engine.world;

import com.aether.core.spatial.PackedPos;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable chunk- and section-partitioned batch of block edits (plus optional BlockEntity NBT payloads)
 * using primitive FastUtil maps and Mojang's exact {@code SectionPos} local short packing
 * {@code ((lx << 8) | (lz << 4) | ly)}.
 */
public final class BlockEditBatch {

    static final class ChunkEdits {
        final int chunkX;
        final int chunkZ;
        final Int2ObjectOpenHashMap<Short2ObjectOpenHashMap<BlockData>> sections = new Int2ObjectOpenHashMap<>(4);
        @Nullable Int2ObjectOpenHashMap<Short2ObjectOpenHashMap<byte[]>> blockEntities;
        int blockCount;
        int blockEntityCount;

        ChunkEdits(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        void put(int x, int y, int z, BlockData data, byte @Nullable [] nbtBytes) {
            int sectionY = y >> 4;
            short local = packSectionLocal(x, y, z);
            Short2ObjectOpenHashMap<BlockData> section = sections.get(sectionY);
            if (section == null) {
                section = new Short2ObjectOpenHashMap<>(16);
                sections.put(sectionY, section);
            }
            if (section.put(local, data) == null) {
                blockCount++;
            }
            if (nbtBytes != null && nbtBytes.length > 0) {
                putBlockEntity(sectionY, local, nbtBytes);
            } else if (blockEntities != null) {
                Short2ObjectOpenHashMap<byte[]> beSec = blockEntities.get(sectionY);
                if (beSec != null && beSec.remove(local) != null) blockEntityCount--;
            }
        }

        private void putBlockEntity(int sectionY, short local, byte[] nbtBytes) {
            if (blockEntities == null) blockEntities = new Int2ObjectOpenHashMap<>(2);
            Short2ObjectOpenHashMap<byte[]> beSec = blockEntities.get(sectionY);
            if (beSec == null) {
                beSec = new Short2ObjectOpenHashMap<>(4);
                blockEntities.put(sectionY, beSec);
            }
            if (beSec.put(local, nbtBytes) == null) blockEntityCount++;
        }

        @Nullable Short2ObjectOpenHashMap<byte[]> blockEntitiesForSection(int sectionY) {
            return blockEntities != null ? blockEntities.get(sectionY) : null;
        }

        ChunkEdits copy() {
            ChunkEdits clone = new ChunkEdits(chunkX, chunkZ);
            clone.blockCount = blockCount;
            clone.blockEntityCount = blockEntityCount;
            sections.int2ObjectEntrySet().fastForEach(e -> clone.sections.put(e.getIntKey(), e.getValue().clone()));
            if (blockEntities != null) {
                clone.blockEntities = new Int2ObjectOpenHashMap<>(blockEntities.size());
                blockEntities.int2ObjectEntrySet().fastForEach(e -> {
                    Short2ObjectOpenHashMap<byte[]> secCopy = new Short2ObjectOpenHashMap<>(e.getValue().size());
                    e.getValue().short2ObjectEntrySet().fastForEach(be -> secCopy.put(be.getShortKey(), be.getValue().clone()));
                    clone.blockEntities.put(e.getIntKey(), secCopy);
                });
            }
            return clone;
        }
    }

    private final Long2ObjectOpenHashMap<ChunkEdits> chunks;
    private final int totalBlocks;
    private final int totalBlockEntities;

    private BlockEditBatch(Long2ObjectOpenHashMap<ChunkEdits> chunks, int totalBlocks, int totalBlockEntities) {
        this.chunks = chunks;
        this.totalBlocks = totalBlocks;
        this.totalBlockEntities = totalBlockEntities;
    }

    public static Builder builder() { return new Builder(); }

    public static short packSectionLocal(int x, int y, int z) {
        return (short) (((x & 15) << 8) | ((z & 15) << 4) | (y & 15));
    }

    public static int unpackLocalX(short packed) { return (packed >>> 8) & 15; }
    public static int unpackLocalY(short packed) { return packed & 15; }
    public static int unpackLocalZ(short packed) { return (packed >>> 4) & 15; }

    public int blockCount() { return totalBlocks; }
    public int blockEntityCount() { return totalBlockEntities; }
    public int chunkCount() { return chunks.size(); }
    public long[] chunkKeys() { return chunks.keySet().toLongArray(); }
    public boolean isEmpty() { return totalBlocks == 0; }

    Long2ObjectOpenHashMap<ChunkEdits> rawChunks() { return chunks; }

    /** Mutable builder accumulating chunk-grouped block edits into an immutable {@link BlockEditBatch}. */
    public static final class Builder {
        private final Long2ObjectOpenHashMap<ChunkEdits> chunks = new Long2ObjectOpenHashMap<>(8);
        private @Nullable BlockData cachedAir;
        private int totalBlocks;
        private int totalBlockEntities;
        private boolean built;

        private Builder() {}

        public Builder set(int x, int y, int z, BlockData data) {
            return set(x, y, z, data, null);
        }

        public Builder set(int x, int y, int z, BlockData data, byte @Nullable [] blockEntityNbt) {
            Objects.requireNonNull(data, "data");
            int cx = x >> 4, cz = z >> 4;
            long key = PackedPos.packChunk(cx, cz);
            ChunkEdits chunk = chunks.get(key);
            if (chunk == null) {
                chunk = new ChunkEdits(cx, cz);
                chunks.put(key, chunk);
            }
            int blocksBefore = chunk.blockCount;
            int beBefore = chunk.blockEntityCount;
            chunk.put(x, y, z, data, blockEntityNbt);
            totalBlocks += (chunk.blockCount - blocksBefore);
            totalBlockEntities += (chunk.blockEntityCount - beBefore);
            return this;
        }

        public Builder setAir(int x, int y, int z) {
            BlockData air = cachedAir;
            if (air == null) {
                air = Material.AIR.createBlockData();
                cachedAir = air;
            }
            return set(x, y, z, air, null);
        }

        public Builder fillBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BlockData data) {
            Objects.requireNonNull(data, "data");
            int x0 = Math.min(minX, maxX), x1 = Math.max(minX, maxX);
            int y0 = Math.min(minY, maxY), y1 = Math.max(minY, maxY);
            int z0 = Math.min(minZ, maxZ), z1 = Math.max(minZ, maxZ);
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    for (int z = z0; z <= z1; z++) {
                        set(x, y, z, data, null);
                    }
                }
            }
            return this;
        }

        public BlockEditBatch build() {
            Long2ObjectOpenHashMap<ChunkEdits> snapshot = new Long2ObjectOpenHashMap<>(chunks.size());
            chunks.long2ObjectEntrySet().fastForEach(e -> snapshot.put(e.getLongKey(), e.getValue().copy()));
            return new BlockEditBatch(snapshot, totalBlocks, totalBlockEntities);
        }

        BlockEditBatch buildOnce() {
            if (built) throw new IllegalStateException("BlockEditBatch.Builder already consumed");
            built = true;
            return new BlockEditBatch(chunks, totalBlocks, totalBlockEntities);
        }
    }
}

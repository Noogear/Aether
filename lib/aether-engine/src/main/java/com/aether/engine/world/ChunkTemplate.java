package com.aether.engine.world;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.bukkit.Bukkit;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.structure.StructureRotation;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Immutable palette-indexed 3D structure template with optional BlockEntity NBT payloads (chests, signs,
 * spawners), native Paper {@link BlockData#rotate(StructureRotation)} directional rotation, and fast
 * {@code LZ4} binary compression via {@link ChunkTemplateCodec}.
 */
public final class ChunkTemplate {

    private static final String AIR_STATE = "minecraft:air";

    record Bounds(int sizeX, int sizeY, int sizeZ, int originX, int originY, int originZ) {
        Bounds {
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
                throw new IllegalArgumentException("Template dimensions must be positive");
            }
        }

        int volume() {
            return Math.multiplyExact(Math.multiplyExact(sizeX, sizeY), sizeZ);
        }
    }

    private final Bounds bounds;
    private final TemplateContent content;
    private final String[] palette;
    private final int[] indices;
    private final @Nullable Int2ObjectOpenHashMap<byte[]> blockEntities;
    private volatile BlockData @Nullable [] cachedNonePalette;

    ChunkTemplate(Bounds bounds, String[] palette, int[] indices, @Nullable Int2ObjectOpenHashMap<byte[]> blockEntities,
                  TemplateContent content) {
        int volume = bounds.volume();
        if (indices.length != volume) {
            throw new IllegalArgumentException("Indices length " + indices.length + " != volume " + volume);
        }
        this.bounds = bounds;
        this.content = content;
        this.palette = palette;
        this.indices = indices;
        this.blockEntities = (blockEntities == null || blockEntities.isEmpty()) ? null : blockEntities;
    }

    public static Builder builder(int sizeX, int sizeY, int sizeZ, int originX, int originY, int originZ) {
        return new Builder(new Bounds(sizeX, sizeY, sizeZ, originX, originY, originZ));
    }

    public int sizeX() { return bounds.sizeX(); }
    public int sizeY() { return bounds.sizeY(); }
    public int sizeZ() { return bounds.sizeZ(); }
    public int originX() { return bounds.originX(); }
    public int originY() { return bounds.originY(); }
    public int originZ() { return bounds.originZ(); }
    public int volume() { return indices.length; }
    public TemplateContent content() { return content; }

    /** Shares the immutable block palette while attaching optional biome and entity data. */
    public ChunkTemplate withContent(TemplateContent layers) {
        layers.validate(sizeX(), sizeY(), sizeZ());
        return new ChunkTemplate(bounds, palette, indices, blockEntities, layers);
    }


    /** Strips inventory data for selected coordinates without altering the template or block states. */
    public ChunkTemplate clearInventories(BlockFilter filter) {
        if (blockEntities == null) return this;
        var changed = TemplateNbt.clearInventories(this, blockEntities, filter);
        return changed == blockEntities ? this : new ChunkTemplate(bounds, palette, indices, changed, content);
    }

    /** Rewrites only the visible and filtered messages of regular and hanging signs. */
    public ChunkTemplate withSignText(java.util.function.UnaryOperator<String> rewrite) {
        if (blockEntities == null) return this;
        var changed = TemplateNbt.signs(this, blockEntities, rewrite);
        return changed == blockEntities ? this : new ChunkTemplate(bounds, palette, indices, changed, content);
    }

    /** Compiles an inclusive local window relative to the template's world minimum without copying its palette or NBT. */
    public BlockEditBatch toEditBatchWindow(int x, int y, int z, RegionBox local, boolean skipAir) {
        return toEditBatchWindow(x, y, z, local, skipAir, null);
    }

    BlockEditBatch toEditBatchWindow(int x, int y, int z, RegionBox local, boolean skipAir,
                                     @Nullable Function<String, BlockData> parser) {
        if (local.minX() < 0 || local.minY() < 0 || local.minZ() < 0 || local.maxX() >= sizeX()
                || local.maxY() >= sizeY() || local.maxZ() >= sizeZ()) throw new IllegalArgumentException("Invalid window");
        var states = resolveCachedOrFresh(StructureRotation.NONE, skipAir || !content.saveAir(), parser);
        var batch = BlockEditBatch.builder();
        for (int layer = local.minY(); layer <= local.maxY(); layer++) {
            appendRotatedLayer(batch, states, StructureRotation.NONE, layer, x, y, z, local);
        }
        return batch.buildOnce();
    }

    /** Cache weight including block indices, optional payloads and the state palette. */
    public int estimatedBytes() { return content.estimatedBytes(this); }

    public int paletteSize() { return palette.length; }
    public int blockEntityCount() { return blockEntities != null ? blockEntities.size() : 0; }

    public String stateAt(int lx, int ly, int lz) {
        return palette[indices[flatIndex(lx, ly, lz, bounds.sizeX(), bounds.sizeZ())]];
    }

    public byte @Nullable [] blockEntityNbtAt(int lx, int ly, int lz) {
        if (blockEntities == null) return null;
        byte[] raw = blockEntities.get(flatIndex(lx, ly, lz, bounds.sizeX(), bounds.sizeZ()));
        return raw != null ? raw.clone() : null;
    }

    /** Rotates coordinates, BlockEntity slots, and directional block-state properties using Paper {@link BlockData#rotate}. */
    public ChunkTemplate rotate(StructureRotation rotation) {
        Objects.requireNonNull(rotation, "rotation");
        return rotate(rotation, ChunkTemplate::rotateStateViaBukkit);
    }

    ChunkTemplate rotate(StructureRotation rotation, BiFunction<String, StructureRotation, String> stateRotator) {
        if (rotation == StructureRotation.NONE) return this;
        ChunkTemplate geom = rotateGeometrySinglePass(rotation);
        String[] rotatedPalette = new String[geom.palette.length];
        for (int i = 0; i < geom.palette.length; i++) {
            rotatedPalette[i] = isAirState(geom.palette[i]) ? geom.palette[i] : stateRotator.apply(geom.palette[i], rotation);
        }
        return new ChunkTemplate(geom.bounds, rotatedPalette, geom.indices, geom.blockEntities, geom.content);
    }

    /**
     * Returns a copy with {@code nbtBytes} attached to every voxel whose palette state begins with
     * {@code statePrefix}, or {@code this} immediately if no matching palette entry exists.
     */
    public ChunkTemplate withBlockEntityNbtForPrefix(String statePrefix, byte[] nbtBytes) {
        Objects.requireNonNull(statePrefix, "statePrefix");
        Objects.requireNonNull(nbtBytes, "nbtBytes");
        if (nbtBytes.length == 0) return this;
        boolean[] matching = null;
        for (int i = 0; i < palette.length; i++) {
            if (palette[i].startsWith(statePrefix)) {
                if (matching == null) matching = new boolean[palette.length];
                matching[i] = true;
            }
        }
        if (matching == null) return this;
        Int2ObjectOpenHashMap<byte[]> nextBe = blockEntities != null
                ? new Int2ObjectOpenHashMap<>(blockEntities) : new Int2ObjectOpenHashMap<>(4);
        byte[] copy = nbtBytes.clone();
        for (int i = 0; i < indices.length; i++) {
            if (matching[indices[i]]) nextBe.put(i, copy);
        }
        return new ChunkTemplate(bounds, palette, indices, nextBe, content);
    }

    /** Appends all voxels directly into {@code batch} reusing a shared {@code BlockData} cache across columns. */
    public void appendToBatch(
            BlockEditBatch.Builder batch, int baseX, int baseY, int baseZ,
            boolean skipAir, Map<String, BlockData> sharedCache
    ) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(sharedCache, "sharedCache");
        appendToBatchTrusted(batch, baseX, baseY, baseZ, skipAir, sharedCache, Bukkit::createBlockData);
    }

    void appendToBatch(
            BlockEditBatch.Builder batch, int baseX, int baseY, int baseZ,
            boolean skipAir, Map<String, BlockData> sharedCache, Function<String, BlockData> resolver
    ) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(sharedCache, "sharedCache");
        Objects.requireNonNull(resolver, "resolver");
        appendToBatchTrusted(batch, baseX, baseY, baseZ, skipAir, sharedCache, resolver);
    }

    private void appendToBatchTrusted(
            BlockEditBatch.Builder batch, int baseX, int baseY, int baseZ,
            boolean skipAir, Map<String, BlockData> sharedCache, Function<String, BlockData> resolver
    ) {
        BlockData[] resolved = new BlockData[palette.length];
        for (int i = 0; i < palette.length; i++) {
            String state = palette[i];
            if (included(state, skipAir || !content.saveAir())) {
                resolved[i] = sharedCache.computeIfAbsent(state, resolver);
            }
        }
        for (int y = 0; y < bounds.sizeY(); y++) {
            appendRotatedLayer(batch, resolved, StructureRotation.NONE, y, baseX, baseY, baseZ, null);
        }
    }

    /** Compiles this template (with native {@link BlockData#rotate} directional rotation) into a {@link BlockEditBatch}. */
    public BlockEditBatch toEditBatch(
            int anchorX, int anchorY, int anchorZ, StructureRotation rotation, boolean skipAir
    ) {
        return toEditBatch(anchorX, anchorY, anchorZ, rotation, skipAir, null);
    }

    BlockEditBatch toEditBatch(
            int anchorX, int anchorY, int anchorZ, StructureRotation rotation, boolean skipAir,
            @Nullable Function<String, BlockData> parser
    ) {
        Objects.requireNonNull(rotation, "rotation");
        BlockData[] resolved = resolveCachedOrFresh(rotation, skipAir || !content.saveAir(), parser);
        BlockEditBatch.Builder batch = BlockEditBatch.builder();
        int sx = bounds.sizeX(), sy = bounds.sizeY(), sz = bounds.sizeZ();
        int ox = rotX(rotation, bounds.originX(), bounds.originZ(), sx, sz);
        int oz = rotZ(rotation, bounds.originX(), bounds.originZ(), sx, sz);
        int baseX = anchorX - ox, baseY = anchorY - bounds.originY(), baseZ = anchorZ - oz;
        for (int y = 0; y < sy; y++) {
            appendRotatedLayer(batch, resolved, rotation, y, baseX, baseY, baseZ, null);
        }
        return batch.buildOnce();
    }

    private void appendRotatedLayer(
            BlockEditBatch.Builder batch, BlockData[] resolved, StructureRotation rotation,
            int y, int baseX, int baseY, int baseZ, @Nullable RegionBox local
    ) {
        int sx = bounds.sizeX(), sz = bounds.sizeZ();
        int minX = local == null ? 0 : local.minX(), maxX = local == null ? sx - 1 : local.maxX();
        int minZ = local == null ? 0 : local.minZ(), maxZ = local == null ? sz - 1 : local.maxZ();
        for (int z = minZ; z <= maxZ; z++) {
            int idx = flatIndex(minX, y, z, sx, sz);
            for (int x = minX; x <= maxX; x++) {
                BlockData data = resolved[indices[idx]];
                if (data != null) {
                    int wx = baseX + rotX(rotation, x, z, sx, sz);
                    int wz = baseZ + rotZ(rotation, x, z, sx, sz);
                    byte[] nbt = blockEntities != null ? blockEntities.get(idx) : null;
                    if (local != null && nbt != null) TemplateNbt.validateBlock(nbt, data);
                    batch.set(wx, baseY + y, wz, data, nbt);
                }
                idx++;
            }
        }
    }

    private BlockData[] resolveCachedOrFresh(
            StructureRotation rotation, boolean skipAir, @Nullable Function<String, BlockData> parser
    ) {
        if (parser == null && rotation == StructureRotation.NONE && skipAir) {
            BlockData[] cached = cachedNonePalette;
            if (cached != null) return cached;
            BlockData[] built = resolvePalette(palette, rotation, true, Bukkit::createBlockData);
            cachedNonePalette = built;
            return built;
        }
        return resolvePalette(palette, rotation, skipAir, parser != null ? parser : Bukkit::createBlockData);
    }

    public byte[] toLz4Bytes() throws IOException { return ChunkTemplateCodec.encodeLz4(this); }
    public static ChunkTemplate fromLz4Bytes(byte[] encoded) throws IOException {
        return ChunkTemplateCodec.decodeLz4(Objects.requireNonNull(encoded, "encoded"));
    }

    /** Atomically saves this LZ4 template via temp-file move (crash-safe against partial writes). */
    public void saveToFile(Path path) throws IOException {
        AtomicFiles.writeAtomic(path, toLz4Bytes());
    }

    public static ChunkTemplate loadFromFile(Path path) throws IOException {
        return ChunkTemplateCodec.read(path);
    }

    /** Saves this template off-tick on the {@link BackgroundIoExecutor.IoDomain#DISK} virtual-thread bulkhead. */
    public CompletableFuture<Void> saveToFileAsync(Path path, BackgroundIoExecutor diskIo) {
        Objects.requireNonNull(diskIo, "diskIo");
        return diskIo.run(() -> {
            try {
                saveToFile(path);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    /** Loads and decompresses a template off-tick on the {@link BackgroundIoExecutor.IoDomain#DISK} virtual-thread bulkhead. */
    public static CompletableFuture<ChunkTemplate> loadFromFileAsync(Path path, BackgroundIoExecutor diskIo) {
        Objects.requireNonNull(diskIo, "diskIo");
        return diskIo.supply(() -> {
            try {
                return loadFromFile(path);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    String[] rawPalette() { return palette; }
    int[] rawIndices() { return indices; }
    @Nullable Int2ObjectOpenHashMap<byte[]> rawBlockEntities() { return blockEntities; }

    private ChunkTemplate rotateGeometrySinglePass(StructureRotation rotation) {
        int sx = bounds.sizeX(), sy = bounds.sizeY(), sz = bounds.sizeZ();
        boolean swap = rotation == StructureRotation.CLOCKWISE_90 || rotation == StructureRotation.COUNTERCLOCKWISE_90;
        int nextSizeX = swap ? sz : sx, nextSizeZ = swap ? sx : sz;
        int[] rotated = new int[indices.length];
        Int2ObjectOpenHashMap<byte[]> rotatedBe = blockEntities != null ? new Int2ObjectOpenHashMap<>(blockEntities.size()) : null;
        for (int y = 0; y < sy; y++) {
            rotateLayer(rotation, y, nextSizeX, nextSizeZ, rotated, rotatedBe);
        }
        Bounds nextBounds = new Bounds(
                nextSizeX, sy, nextSizeZ,
                rotX(rotation, bounds.originX(), bounds.originZ(), sx, sz), bounds.originY(),
                rotZ(rotation, bounds.originX(), bounds.originZ(), sx, sz)
        );
        return new ChunkTemplate(nextBounds, palette, rotated, rotatedBe, content.rotate(rotation, sx, sz));
    }

    private void rotateLayer(
            StructureRotation rotation, int y, int nextSizeX, int nextSizeZ,
            int[] rotated, @Nullable Int2ObjectOpenHashMap<byte[]> rotatedBe
    ) {
        int sx = bounds.sizeX(), sz = bounds.sizeZ();
        for (int z = 0; z < sz; z++) {
            for (int x = 0; x < sx; x++) {
                int nx = rotX(rotation, x, z, sx, sz), nz = rotZ(rotation, x, z, sx, sz);
                int oldIdx = flatIndex(x, y, z, sx, sz);
                int newIdx = flatIndex(nx, y, nz, nextSizeX, nextSizeZ);
                rotated[newIdx] = indices[oldIdx];
                if (rotatedBe != null && blockEntities != null) {
                    byte[] be = blockEntities.get(oldIdx);
                    if (be != null) rotatedBe.put(newIdx, be);
                }
            }
        }
    }

    private static int rotX(StructureRotation r, int x, int z, int sx, int sz) {
        return switch (r) {
            case CLOCKWISE_90 -> (sz - 1) - z;
            case CLOCKWISE_180 -> (sx - 1) - x;
            case COUNTERCLOCKWISE_90 -> z;
            case NONE -> x;
        };
    }

    private static int rotZ(StructureRotation r, int x, int z, int sx, int sz) {
        return switch (r) {
            case CLOCKWISE_90 -> x;
            case CLOCKWISE_180 -> (sz - 1) - z;
            case COUNTERCLOCKWISE_90 -> (sx - 1) - x;
            case NONE -> z;
        };
    }

    private static BlockData[] resolvePalette(
            String[] palette, StructureRotation rotation, boolean skipAir, Function<String, BlockData> parser
    ) {
        BlockData[] resolved = new BlockData[palette.length];
        for (int i = 0; i < palette.length; i++) {
            if (included(palette[i], skipAir)) {
                BlockData data = parser.apply(palette[i]);
                if (rotation != StructureRotation.NONE) data.rotate(rotation);
                resolved[i] = data;
            }
        }
        return resolved;
    }

    private static String rotateStateViaBukkit(String stateString, StructureRotation rotation) {
        BlockData data = Bukkit.createBlockData(stateString);
        data.rotate(rotation);
        return data.getAsString();
    }

    private static int flatIndex(int lx, int ly, int lz, int sx, int sz) {
        return (ly * sz + lz) * sx + lx;
    }

    private static boolean included(String state, boolean skipAir) {
        return !"minecraft:structure_void".equals(state) && !(skipAir && isAirState(state));
    }

    static boolean isAirState(String state) {
        return AIR_STATE.equals(state) || "minecraft:cave_air".equals(state) || "minecraft:void_air".equals(state);
    }

    /** Mutable builder constructing a palette-compressed {@link ChunkTemplate}. */
    public static final class Builder {
        private final Bounds bounds;
        private final List<String> palette = new ArrayList<>(16);
        private final Object2IntOpenHashMap<String> paletteIndex = new Object2IntOpenHashMap<>(16);
        private final int[] indices;
        private @Nullable Int2ObjectOpenHashMap<byte[]> blockEntities;

        private Builder(Bounds bounds) {
            this.bounds = bounds;
            this.indices = new int[bounds.volume()];
            this.paletteIndex.defaultReturnValue(-1);
            intern(AIR_STATE);
        }

        public Builder set(int lx, int ly, int lz, String blockStateString) {
            Objects.requireNonNull(blockStateString, "blockStateString");
            indices[checkedIndex(lx, ly, lz)] = intern(blockStateString);
            return this;
        }

        public Builder set(int lx, int ly, int lz, BlockData data) {
            return set(lx, ly, lz, Objects.requireNonNull(data, "data").getAsString());
        }

        public Builder setBlockEntityNbt(int lx, int ly, int lz, byte[] nbtBytes) {
            Objects.requireNonNull(nbtBytes, "nbtBytes");
            if (nbtBytes.length > 0) {
                if (blockEntities == null) blockEntities = new Int2ObjectOpenHashMap<>(4);
                blockEntities.put(checkedIndex(lx, ly, lz), nbtBytes.clone());
            }
            return this;
        }

        public ChunkTemplate build() {
            Int2ObjectOpenHashMap<byte[]> beCopy = blockEntities != null ? blockEntities.clone() : null;
            return new ChunkTemplate(bounds, palette.toArray(String[]::new), indices.clone(), beCopy, TemplateContent.EMPTY);
        }

        private int checkedIndex(int lx, int ly, int lz) {
            if (lx < 0 || lx >= bounds.sizeX() || ly < 0 || ly >= bounds.sizeY() || lz < 0 || lz >= bounds.sizeZ()) {
                throw new IndexOutOfBoundsException("Local coord out of bounds: (" + lx + "," + ly + "," + lz + ")");
            }
            return flatIndex(lx, ly, lz, bounds.sizeX(), bounds.sizeZ());
        }

        private int intern(String state) {
            int existing = paletteIndex.getInt(state);
            if (existing >= 0) return existing;
            int id = palette.size();
            palette.add(state);
            paletteIndex.put(state, id);
            return id;
        }
    }
}

package com.aether.engine.world;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.WorldEditEngine.BiomeFillOptions;
import org.bukkit.World;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Immutable selection of chunk columns, fixed before authorizing or pricing a biome edit. */
@ThreadSafe
public final class BiomeFillPlan {
    private final UUID worldId;
    private final RegionBox box;
    private final BiomeFillOptions options;
    private final int requestedChunks;
    private final long[] keys;

    private BiomeFillPlan(UUID worldId, RegionBox box, BiomeFillOptions options, int requestedChunks, long[] keys) {
        this.worldId = worldId;
        this.box = box;
        this.options = options;
        this.requestedChunks = requestedChunks;
        this.keys = keys;
    }

    public UUID worldId() { return worldId; }
    public RegionBox box() { return box; }
    public int requestedChunks() { return requestedChunks; }
    public int chunkCount() { return keys.length; }
    public long[] chunkKeys() { return keys.clone(); }
    BiomeFillOptions options() { return options; }

    long[] checkedKeys(World world) {
        if (!worldId.equals(world.getUID())) throw new IllegalArgumentException("Biome plan belongs to another world");
        if (keys.length == 0) throw new IllegalStateException("No generated chunks in biome selection");
        return keys;
    }

    static CompletableFuture<BiomeFillPlan> prepare(World world, RegionBox box, BiomeFillOptions options, Executor next) {
        if (box.maxY() < world.getMinHeight() || box.minY() >= world.getMaxHeight()) {
            throw new IllegalArgumentException("Biome selection outside world");
        }
        UUID id = world.getUID();
        var keys = WorldEditEngine.rectangle(box.minX() >> 4, box.minZ() >> 4, box.maxX() >> 4, box.maxZ() >> 4);
        if (options.generateMissing()) {
            return CompletableFuture.completedFuture(new BiomeFillPlan(id, box, options, keys.length, keys));
        }
        var present = new boolean[keys.length];
        return ChunkWaves.run(keys.length, options.chunksPerWave(), next, i -> probe(world, keys[i], present, i))
                .thenApply(ignored -> new BiomeFillPlan(id, box, options, keys.length, selected(keys, present)));
    }

    private static CompletableFuture<Void> probe(World world, long key, boolean[] present, int i) {
        int x = PackedPos.chunkX(key), z = PackedPos.chunkZ(key);
        if (world.isChunkLoaded(x, z)) {
            present[i] = true;
            return CompletableFuture.completedFuture(null);
        }
        // CraftWorld.isChunkGenerated can block on the main thread. Request a full chunk without generation.
        return world.getChunkAtAsync(x, z, false).thenAccept(chunk -> present[i] = chunk != null);
    }

    private static long[] selected(long[] keys, boolean[] present) {
        int n = 0;
        for (int i = 0; i < keys.length; i++) {
            if (present[i]) keys[n++] = keys[i];
        }
        return n == keys.length ? keys : Arrays.copyOf(keys, n);
    }
}

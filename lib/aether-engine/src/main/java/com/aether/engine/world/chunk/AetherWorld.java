package com.aether.engine.world.chunk;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Per-world container managing active and persisted {@link AetherChunk} attachment records
 * keyed by primitive packed chunk coordinates.
 */
@ThreadSafe
public final class AetherWorld {

    private final UUID worldId;
    private final ChunkKeyRegistry keys;
    private final Consumer<Throwable> errorHandler;
    private final LongChunkTable<AetherChunk> chunks = LongChunkTable.create();

    AetherWorld(UUID worldId, ChunkKeyRegistry keys, Consumer<Throwable> errorHandler) {
        this.worldId = Objects.requireNonNull(worldId, "worldId");
        this.keys = Objects.requireNonNull(keys, "keys");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
    }

    public UUID worldId() {
        return worldId;
    }

    public int chunkCount() {
        return chunks.size();
    }

    /** Looks up a tracked chunk by packed chunk coordinate, or {@code null} if absent. */
    @HotPath
    public @Nullable AetherChunk findChunk(long chunkKey) {
        return chunks.get(chunkKey);
    }

    /** Looks up a tracked chunk by chunk coordinates, or {@code null} if absent. */
    @HotPath
    public @Nullable AetherChunk findChunk(int chunkX, int chunkZ) {
        return chunks.get(PackedPos.packChunk(chunkX, chunkZ));
    }

    /** Looks up a tracked chunk containing the given block column, or {@code null} if absent. */
    @HotPath
    public @Nullable AetherChunk findChunkAtBlock(int blockX, int blockZ) {
        return chunks.get(PackedPos.packChunk(blockX >> 4, blockZ >> 4));
    }

    /** Returns a live (non-unloaded) chunk container for {@code chunkKey}, creating it if needed. */
    public AetherChunk getOrCreateChunk(long chunkKey) {
        while (true) {
            AetherChunk existing = chunks.get(chunkKey);
            if (existing != null) {
                if (!existing.isUnloaded()) {
                    return existing;
                }
                chunks.remove(chunkKey, existing);
                continue;
            }
            AetherChunk created = new AetherChunk(worldId, chunkKey, Math.max(8, keys.size() + 4), errorHandler);
            AetherChunk raced = chunks.putIfAbsent(chunkKey, created);
            if (raced == null) {
                return created;
            }
            if (!raced.isUnloaded()) {
                return raced;
            }
            chunks.remove(chunkKey, raced);
        }
    }

    /** Returns a live (non-unloaded) chunk container for {@code (chunkX, chunkZ)}, creating it if needed. */
    public AetherChunk getOrCreateChunk(int chunkX, int chunkZ) {
        return getOrCreateChunk(PackedPos.packChunk(chunkX, chunkZ));
    }

    /** Marks the chunk active and fires registered {@code onActivate} callbacks outside locks. */
    public void onChunkLoad(long chunkKey) {
        AetherChunk chunk = getOrCreateChunk(chunkKey);
        chunk.activate(keys.snapshot());
        if (chunk.isUnloaded()) {
            chunks.remove(chunkKey, chunk);
        }
    }

    /** Deactivates the chunk, prunes non-persistent attachments, and retires it when empty. */
    public void onChunkUnload(long chunkKey) {
        AetherChunk chunk = chunks.get(chunkKey);
        if (chunk == null) {
            return;
        }
        if (chunk.deactivateAndPrune(keys.snapshot())) {
            chunks.remove(chunkKey, chunk);
        }
    }

    /** Retires an empty inactive chunk container so unused coordinates release memory promptly. */
    public void retireIfEmpty(AetherChunk chunk) {
        Objects.requireNonNull(chunk, "chunk");
        if (chunk.tryRetireIfEmptyInactive()) {
            chunks.remove(chunk.chunkKey(), chunk);
        }
    }

    /** Visits every currently tracked chunk snapshot outside table locks. */
    public void forEachChunk(Consumer<AetherChunk> visitor) {
        Objects.requireNonNull(visitor, "visitor");
        chunks.forEachValue(visitor);
    }

    void detachKey(ChunkKey<?> key) {
        chunks.forEachValue(chunk -> {
            chunk.detachSlot(key);
            if (chunk.tryRetireIfEmptyInactive()) {
                chunks.remove(chunk.chunkKey(), chunk);
            }
        });
    }

    void unloadAll(ChunkKey<?>[] activeKeys) {
        chunks.forEachValue(chunk -> chunk.forceUnload(activeKeys));
        chunks.clear();
    }
}

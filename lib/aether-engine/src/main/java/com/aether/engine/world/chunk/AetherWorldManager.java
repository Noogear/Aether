package com.aether.engine.world.chunk;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import org.bukkit.World;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Central coordinator mapping loaded worlds to {@link AetherWorld} attachment tables and
 * owning the shared {@link ChunkKeyRegistry} and chunk lifecycle listener registration.
 */
@ThreadSafe
public final class AetherWorldManager implements AutoCloseable {

    private final ConcurrentHashMap<UUID, AetherWorld> worlds = new ConcurrentHashMap<>();
    private final ChunkKeyRegistry keys;
    private final Consumer<Throwable> errorHandler;
    private final ChunkLifecycleListener listener;

    public AetherWorldManager() {
        this(AetherWorldManager::logError);
    }

    public AetherWorldManager(Consumer<Throwable> errorHandler) {
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.keys = new ChunkKeyRegistry(this::detachKeyFromAll);
        this.listener = new ChunkLifecycleListener(this);
    }

    /** Creates an isolated standalone manager suitable for headless unit tests and benchmarks. */
    public static AetherWorldManager forStandalone() {
        return new AetherWorldManager();
    }

    public ChunkKeyRegistry keys() {
        return keys;
    }

    public @Nullable AetherWorld findWorld(UUID worldId) {
        return worlds.get(Objects.requireNonNull(worldId, "worldId"));
    }

    public AetherWorld world(UUID worldId) {
        Objects.requireNonNull(worldId, "worldId");
        return worlds.computeIfAbsent(worldId, id -> new AetherWorld(id, keys, errorHandler));
    }

    public AetherWorld world(World bukkitWorld) {
        return world(Objects.requireNonNull(bukkitWorld, "bukkitWorld").getUID());
    }

    @HotPath
    public @Nullable AetherChunk findChunk(UUID worldId, long chunkKey) {
        AetherWorld world = worlds.get(worldId);
        return world != null ? world.findChunk(chunkKey) : null;
    }

    @HotPath
    public @Nullable AetherChunk findChunkAtBlock(UUID worldId, int blockX, int blockZ) {
        AetherWorld world = worlds.get(worldId);
        return world != null ? world.findChunk(PackedPos.packChunk(blockX >> 4, blockZ >> 4)) : null;
    }

    public void onChunkLoad(UUID worldId, long chunkKey) {
        world(worldId).onChunkLoad(chunkKey);
    }

    public void onChunkUnload(UUID worldId, long chunkKey) {
        AetherWorld world = worlds.get(worldId);
        if (world != null) {
            world.onChunkUnload(chunkKey);
        }
    }

    /** Force-unloads and removes all chunk attachments belonging to {@code worldId}. */
    public void unloadWorld(UUID worldId) {
        AetherWorld removed = worlds.remove(Objects.requireNonNull(worldId, "worldId"));
        if (removed != null) {
            removed.unloadAll(keys.snapshot());
        }
    }

    /** Pre-registers already loaded worlds; safely skips stub worlds lacking loaded chunk access. */
    public void attachLoadedWorlds(Iterable<? extends World> loadedWorlds) {
        Objects.requireNonNull(loadedWorlds, "loadedWorlds");
        for (World bukkitWorld : loadedWorlds) {
            if (bukkitWorld != null) {
                world(bukkitWorld.getUID());
            }
        }
    }

    /** Installs the single Bukkit chunk/world lifecycle listener owned by {@code owner}. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        return () -> HandlerList.unregisterAll(listener);
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(listener);
        ChunkKey<?>[] activeKeys = keys.snapshot();
        List<AetherWorld> snapshot = List.copyOf(worlds.values());
        worlds.clear();
        for (AetherWorld world : snapshot) {
            world.unloadAll(activeKeys);
        }
        keys.clear();
    }

    private void detachKeyFromAll(ChunkKey<?> key) {
        for (AetherWorld world : worlds.values()) {
            world.detachKey(key);
        }
    }

    private static void logError(Throwable failure) {
        System.getLogger(AetherWorldManager.class.getName()).log(System.Logger.Level.ERROR, "Chunk callback error", failure);
    }
}

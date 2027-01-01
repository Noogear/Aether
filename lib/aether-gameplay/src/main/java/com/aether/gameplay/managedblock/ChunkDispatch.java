package com.aether.gameplay.managedblock;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import org.bukkit.World;

/** Region scheduling for managed block operations. */
interface ChunkDispatch {
    boolean stopping();
    void runAtBlock(World world, int blockX, int blockZ, Runnable task);
    ResourceScope.Registration expireAtChunk(World world, int chunkX, int chunkZ, long delayMillis, Runnable task);

    static ChunkDispatch using(AetherScheduler scheduler) {
        return new ChunkDispatch() {
            @Override public boolean stopping() { return org.bukkit.Bukkit.isStopping(); }
            @Override public void runAtBlock(World w, int bx, int bz, Runnable t) { scheduler.runAtBlock(w, bx, bz, t); }
            @Override public ResourceScope.Registration expireAtChunk(World w, int cx, int cz, long millis, Runnable restore) {
                return scheduler.runAsyncDelayed(millis, () -> scheduler.runAtChunk(w, cx, cz, restore));
            }
        };
    }
}

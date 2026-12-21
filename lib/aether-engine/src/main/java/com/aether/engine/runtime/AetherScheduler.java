package com.aether.engine.runtime;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.HotPath;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Folia-native, region-aware scheduler backed by direct Moonrise {@link TickThread} ownership checks.
 * Executes inline with zero dispatch overhead when already on the target region/entity thread,
 * and auto-cancels repeating tasks through {@link ResourceScope} on plugin unload.
 */
public final class AetherScheduler {

    private final Plugin owner;
    private final ResourceScope scope;

    public AetherScheduler(Plugin owner, ResourceScope scope) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.scope = Objects.requireNonNull(scope, "scope");
    }

    @HotPath
    public boolean isTickThread() {
        return TickThread.isTickThread();
    }

    @HotPath
    public boolean isOnBlockThread(World world, int blockX, int blockZ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        return TickThread.isTickThreadFor(level, blockX >> 4, blockZ >> 4);
    }

    @HotPath
    public boolean isOnEntityThread(Entity entity) {
        return TickThread.isTickThreadFor(((CraftEntity) entity).getHandle());
    }

    /** Runs inline if already on the owning chunk's region thread; otherwise dispatches to RegionScheduler. */
    public void runAtChunk(World world, int chunkX, int chunkZ, Runnable task) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(task, "task");
        ServerLevel level = ((CraftWorld) world).getHandle();
        if (TickThread.isTickThreadFor(level, chunkX, chunkZ)) {
            task.run();
            return;
        }
        Bukkit.getRegionScheduler().execute(owner, world, chunkX, chunkZ, task);
    }

    /** Runs inline if already on the owning block's region thread; otherwise dispatches to RegionScheduler. */
    public void runAtBlock(World world, int blockX, int blockZ, Runnable task) {
        runAtChunk(world, blockX >> 4, blockZ >> 4, task);
    }

    /** Runs inline if already on the entity's owning region thread; otherwise dispatches to EntityScheduler. */
    public void runOnEntity(Entity entity, Runnable task, @Nullable Runnable retired) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(task, "task");
        if (isOnEntityThread(entity)) {
            if (entity.isValid()) {
                task.run();
            } else if (retired != null) {
                retired.run();
            }
            return;
        }
        entity.getScheduler().run(owner, ignored -> task.run(), retired);
    }

    /** Always schedules {@code task} for the next entity tick (never runs inline; safe inside container close hooks). */
    public void deferOnEntity(Entity entity, Runnable task, @Nullable Runnable retired) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(task, "task");
        entity.getScheduler().runDelayed(owner, ignored -> task.run(), retired, 1L);
    }

    public Registration runGlobalRepeating(long initialDelayTicks, long periodTicks, Runnable task) {
        Objects.requireNonNull(task, "task");
        ScheduledTask handle = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                owner, ignored -> task.run(), Math.max(1L, initialDelayTicks), Math.max(1L, periodTicks)
        );
        return scope.register(handle::cancel);
    }

    public Registration runGlobalDelayed(long delayTicks, Runnable task) {
        Objects.requireNonNull(task, "task");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = Bukkit.getGlobalRegionScheduler().runDelayed(owner, ignored -> {
            try {
                task.run();
            } finally {
                finished.set(true);
                Registration reg = ref.getAndSet(null);
                if (reg != null) reg.close();
            }
        }, Math.max(1L, delayTicks));
        return bindOneShot(handle, ref, finished);
    }

    public Registration runAsyncRepeating(long initialDelayMs, long periodMs, Runnable task) {
        Objects.requireNonNull(task, "task");
        ScheduledTask handle = Bukkit.getAsyncScheduler().runAtFixedRate(
                owner, ignored -> task.run(), Math.max(0L, initialDelayMs), Math.max(1L, periodMs), TimeUnit.MILLISECONDS
        );
        return scope.register(handle::cancel);
    }

    public Registration runAsyncDelayed(long delayMs, Runnable task) {
        Objects.requireNonNull(task, "task");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = Bukkit.getAsyncScheduler().runDelayed(owner, ignored -> {
            try {
                task.run();
            } finally {
                finished.set(true);
                Registration reg = ref.getAndSet(null);
                if (reg != null) reg.close();
            }
        }, Math.max(1L, delayMs), TimeUnit.MILLISECONDS);
        return bindOneShot(handle, ref, finished);
    }

    public void runAsync(Runnable task) {
        Objects.requireNonNull(task, "task");
        Bukkit.getAsyncScheduler().runNow(owner, ignored -> task.run());
    }

    private Registration bindOneShot(
            ScheduledTask handle,
            AtomicReference<@Nullable Registration> ref,
            AtomicBoolean finished
    ) {
        Registration reg = scope.register(handle::cancel);
        ref.set(reg);
        if (finished.get()) {
            Registration pending = ref.getAndSet(null);
            if (pending != null) pending.close();
        }
        return reg;
    }
}

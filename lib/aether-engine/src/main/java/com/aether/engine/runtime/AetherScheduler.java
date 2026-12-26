package com.aether.engine.runtime;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Folia-native, region-aware scheduler backed by direct Moonrise {@link TickThread} ownership checks.
 * Executes inline with zero dispatch overhead when already on the target region/entity/global thread,
 * auto-detaches {@link ResourceScope} handles on completion or entity retirement, and provides
 * hang-proof {@code supply*} futures and {@link KeyedCoalescer} factories.
 */
@ThreadSafe
public final class AetherScheduler implements ShardedEventLoopGroup.Scheduler {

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
        return Bukkit.isOwnedByCurrentRegion(entity);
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

    /** Terminal feedback only. A departed player must never be a prerequisite for another operation. */
    public Executor replies(CommandSender sender) {
        if (sender instanceof Player player) {
            var server = player.getServer();
            var id = player.getUniqueId();
            return action -> {
                if (server.getPlayer(id) == player) action.run();
            };
        }
        return senderThread(sender);
    }

    /** Capture the command origin before starting work that must return to its owner. */
    public Executor senderThread(CommandSender sender) {
        if (sender instanceof Entity entity) return task -> runOnEntity(entity, task, null);
        if (sender instanceof org.bukkit.command.BlockCommandSender command) {
            var block = command.getBlock();
            World world = block.getWorld();
            int cx = block.getX() >> 4, cz = block.getZ() >> 4;
            return task -> runAtChunk(world, cx, cz, task);
        }
        return this::runGlobal;
    }

    /** Runs inline if already on the entity's owning region thread; otherwise dispatches to EntityScheduler. */
    public void runOnEntity(Entity entity, Runnable task, @Nullable Runnable retired) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(task, "task");
        if (isOnEntityThread(entity)) {
            if (entity.isValid()) task.run();
            else if (retired != null) retired.run();
            return;
        }
        ScheduledTask scheduled = entity.getScheduler().run(owner, ignored -> task.run(), retired);
        if (scheduled == null && retired != null) retired.run();
    }

    /** Always schedules {@code task} for the next entity tick (never runs inline; safe inside container close hooks). */
    public Registration deferOnEntity(Entity entity, Runnable task, @Nullable Runnable retired) {
        return runOnEntityDelayed(entity, 1L, task, retired);
    }

    public Registration runOnEntityDelayed(Entity entity, long delayTicks, Runnable task, @Nullable Runnable retired) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(task, "task");
        requirePositive(delayTicks, "delayTicks");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = entity.getScheduler().runDelayed(owner, ignored -> runOneShotBody(task, ref, finished),
                () -> runOneShotRetired(retired, ref, finished), delayTicks);
        if (handle == null) {
            if (retired != null) retired.run();
            return () -> {};
        }
        return bindOneShot(handle, ref, finished);
    }

    public Registration runOnEntityRepeating(
            Entity entity, long initialDelayTicks, long periodTicks, Runnable task, @Nullable Runnable retired
    ) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(task, "task");
        requirePositive(initialDelayTicks, "initialDelayTicks");
        requirePositive(periodTicks, "periodTicks");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = entity.getScheduler().runAtFixedRate(
                owner, ignored -> task.run(), () -> runOneShotRetired(retired, ref, finished),
                initialDelayTicks, periodTicks
        );
        if (handle == null) {
            if (retired != null) retired.run();
            return () -> {};
        }
        return bindOneShot(handle, ref, finished);
    }

    public Registration runAtChunkDelayed(World world, int chunkX, int chunkZ, long delayTicks, Runnable task) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(task, "task");
        requirePositive(delayTicks, "delayTicks");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = Bukkit.getRegionScheduler().runDelayed(
                owner, world, chunkX, chunkZ, ignored -> runOneShotBody(task, ref, finished), delayTicks
        );
        return bindOneShot(handle, ref, finished);
    }

    public Registration runAtChunkRepeating(
            World world, int chunkX, int chunkZ, long initialDelayTicks, long periodTicks, Runnable task
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(task, "task");
        requirePositive(initialDelayTicks, "initialDelayTicks");
        requirePositive(periodTicks, "periodTicks");
        ScheduledTask handle = Bukkit.getRegionScheduler().runAtFixedRate(
                owner, world, chunkX, chunkZ, ignored -> task.run(),
                initialDelayTicks, periodTicks
        );
        return scope.register(handle::cancel);
    }

    /** Runs inline if already on the global region tick thread; otherwise dispatches to GlobalRegionScheduler. */
    public void runGlobal(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (Bukkit.isGlobalTickThread()) {
            task.run();
            return;
        }
        Bukkit.getGlobalRegionScheduler().execute(owner, task);
    }

    /** Executes {@code supplier} on the entity's tick thread; cancels the returned future if the entity retires. */
    public <T> CompletableFuture<T> supplyOnEntity(Entity entity, Supplier<T> supplier) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(supplier, "supplier");
        CompletableFuture<T> future = new CompletableFuture<>();
        runOnEntity(entity, () -> completeFrom(future, supplier), () -> future.cancel(false));
        return future;
    }

    /** Executes {@code supplier} on the chunk's owning region thread and completes the returned future. */
    public <T> CompletableFuture<T> supplyAtChunk(World world, int chunkX, int chunkZ, Supplier<T> supplier) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(supplier, "supplier");
        CompletableFuture<T> future = new CompletableFuture<>();
        runAtChunk(world, chunkX, chunkZ, () -> completeFrom(future, supplier));
        return future;
    }

    /** Executes {@code supplier} on the global region thread and completes the returned future. */
    public <T> CompletableFuture<T> supplyGlobal(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        CompletableFuture<T> future = new CompletableFuture<>();
        runGlobal(() -> completeFrom(future, supplier));
        return future;
    }

    /** Creates an async {@link KeyedCoalescer} bound to this scheduler's {@link ResourceScope}. */
    public <K> KeyedCoalescer<K> asyncCoalescer(long delayMs, KeyedCoalescer.Mode mode) {
        return scope.own(new KeyedCoalescer<>(delayMs, mode, this::runAsyncDelayed));
    }

    public Registration runGlobalRepeating(long initialDelayTicks, long periodTicks, Runnable task) {
        Objects.requireNonNull(task, "task");
        requirePositive(initialDelayTicks, "initialDelayTicks");
        requirePositive(periodTicks, "periodTicks");
        ScheduledTask handle = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                owner, ignored -> task.run(), initialDelayTicks, periodTicks
        );
        return scope.register(handle::cancel);
    }

    public Registration runGlobalDelayed(long delayTicks, Runnable task) {
        Objects.requireNonNull(task, "task");
        requirePositive(delayTicks, "delayTicks");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = Bukkit.getGlobalRegionScheduler().runDelayed(
                owner, ignored -> runOneShotBody(task, ref, finished), delayTicks
        );
        return bindOneShot(handle, ref, finished);
    }

    @Override
    public Registration runAsyncRepeating(long initialDelayMs, long periodMs, Runnable task) {
        Objects.requireNonNull(task, "task");
        requireNonNegative(initialDelayMs, "initialDelayMs");
        requirePositive(periodMs, "periodMs");
        ScheduledTask handle = Bukkit.getAsyncScheduler().runAtFixedRate(
                owner, ignored -> task.run(), initialDelayMs, periodMs, TimeUnit.MILLISECONDS
        );
        return scope.register(handle::cancel);
    }

    public Registration runAsyncDelayed(long delayMs, Runnable task) {
        Objects.requireNonNull(task, "task");
        requirePositive(delayMs, "delayMs");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledTask handle = Bukkit.getAsyncScheduler().runDelayed(
                owner, ignored -> runOneShotBody(task, ref, finished), delayMs, TimeUnit.MILLISECONDS
        );
        return bindOneShot(handle, ref, finished);
    }

    private static void requirePositive(long value, String name) {
        if (value < 1L) throw new IllegalArgumentException(name + " must be >= 1: " + value);
    }

    private static void requireNonNegative(long value, String name) {
        if (value < 0L) throw new IllegalArgumentException(name + " must be >= 0: " + value);
    }

    @Override
    public void runAsync(Runnable task) {
        Objects.requireNonNull(task, "task");
        try {
            Bukkit.getAsyncScheduler().runNow(owner, ignored -> task.run());
        } catch (IllegalPluginAccessException disabled) {
            throw new RejectedExecutionException("Plugin disabled", disabled);
        }
    }

    private static <T> void completeFrom(CompletableFuture<T> future, Supplier<T> supplier) {
        if (future.isCancelled()) return;
        try {
            future.complete(supplier.get());
        } catch (Throwable ex) {
            future.completeExceptionally(ex);
            if (ex instanceof Error err) throw err;
        }
    }

    private static void runOneShotBody(Runnable task, AtomicReference<@Nullable Registration> ref, AtomicBoolean finished) {
        try {
            task.run();
        } finally {
            detachOneShot(ref, finished);
        }
    }

    private static void runOneShotRetired(@Nullable Runnable retired, AtomicReference<@Nullable Registration> ref, AtomicBoolean finished) {
        try {
            if (retired != null) retired.run();
        } finally {
            detachOneShot(ref, finished);
        }
    }

    private static void detachOneShot(AtomicReference<@Nullable Registration> ref, AtomicBoolean finished) {
        finished.set(true);
        Registration reg = ref.getAndSet(null);
        if (reg != null) reg.close();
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

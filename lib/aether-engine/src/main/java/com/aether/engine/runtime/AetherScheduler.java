package com.aether.engine.runtime;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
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
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Folia-native, region-aware scheduler backed by direct Moonrise {@link TickThread} ownership checks.
 * Executes inline with zero dispatch overhead when already on the target region/entity/global thread,
 * auto-detaches {@link ResourceScope} handles on completion or entity retirement, and provides
 * hang-proof {@code supply*} futures and {@link KeyedCoalescer} factories.
 */
@ThreadSafe
public final class AetherScheduler implements ShardedEventLoopGroup.Scheduler {

    private static final Registration FINISHED = () -> {};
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
        return owner.getServer().isOwnedByCurrentRegion(entity);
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

    /** Players and the local console accept direct component replies. Command blocks are not supported. */
    public Consumer<Component> replyTo(CommandSender sender) {
        Consumer<Component> send = message -> {
            if (!scope.isClosed()) sender.sendMessage(message);
        };
        if (sender instanceof Player || sender instanceof ConsoleCommandSender) return send;
        var thread = senderThread(sender);
        return message -> {
            if (!scope.isClosed()) thread.execute(() -> send.accept(message));
        };
    }

    /** Capture the command origin before starting work that must return to its owner. */
    public Executor senderThread(CommandSender sender) {
        if (sender instanceof Entity entity) return task -> runOnEntity(entity, task, null);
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
        enqueueEntity(entity, task, retired);
    }

    private void enqueueEntity(Entity entity, Runnable task, @Nullable Runnable retired) {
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
        ScheduledTask handle = entity.getScheduler().runDelayed(owner, ignored -> finish(ref, task),
                () -> finish(ref, retired), delayTicks);
        if (handle == null) {
            finish(ref, retired);
            return FINISHED;
        }
        return bind(handle, ref);
    }

    public Registration runOnEntityRepeating(
            Entity entity, long initialDelayTicks, long periodTicks, Runnable task, @Nullable Runnable retired
    ) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(task, "task");
        requirePositive(initialDelayTicks, "initialDelayTicks");
        requirePositive(periodTicks, "periodTicks");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        ScheduledTask handle = entity.getScheduler().runAtFixedRate(
                owner, ignored -> {
                    if (ref.get() != FINISHED) task.run();
                }, () -> finish(ref, retired),
                initialDelayTicks, periodTicks
        );
        if (handle == null) {
            finish(ref, retired);
            return FINISHED;
        }
        return bind(handle, ref);
    }

    public Registration runAtChunkDelayed(World world, int chunkX, int chunkZ, long delayTicks, Runnable task) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(task, "task");
        requirePositive(delayTicks, "delayTicks");
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        ScheduledTask handle = Bukkit.getRegionScheduler().runDelayed(
                owner, world, chunkX, chunkZ, ignored -> finish(ref, task), delayTicks
        );
        return bind(handle, ref);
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

    /** Retiring before the inventory operation starts cancels it. Failures inside it remain failures. */
    public <T> CompletableFuture<T> supplyOnEntity(Entity entity, Supplier<T> supplier) {
        Objects.requireNonNull(entity, "entity");
        if (!isOnEntityThread(entity)) return dispatch((task, retired) -> enqueueEntity(entity, task, retired), supplier);
        if (entity.isValid()) return inline(supplier);
        return CompletableFuture.failedFuture(new java.util.concurrent.CancellationException("Entity retired"));
    }

    /** Executes on the owning region, including rejection in the returned completion. */
    public <T> CompletableFuture<T> supplyAtChunk(World world, int chunkX, int chunkZ, Supplier<T> supplier) {
        if (isOnBlockThread(world, chunkX << 4, chunkZ << 4)) return inline(supplier);
        return dispatch((task, retired) -> Bukkit.getRegionScheduler().execute(owner, world, chunkX, chunkZ, task), supplier);
    }

    /** Only for synchronous config preparation. Native work must inline during startup on a tick thread. */
    public <T> T awaitCompilation(CompletableFuture<T> future) {
        if (future.isDone()) return future.join();
        if (isTickThread()) throw new IllegalStateException("Native compilation did not inline");
        return future.orTimeout(30, TimeUnit.SECONDS).join();
    }

    public <T> CompletableFuture<T> supplyGlobal(Supplier<T> supplier) {
        if (Bukkit.isGlobalTickThread()) return inline(supplier);
        return dispatch((task, retired) -> Bukkit.getGlobalRegionScheduler().execute(owner, task), supplier);
    }

    private <T> CompletableFuture<T> inline(Supplier<T> supplier) {
        var result = new CompletableFuture<T>();
        if (scope.isClosed()) result.cancel(false);
        else completeFrom(result, supplier);
        return result;
    }

    <T> CompletableFuture<T> dispatch(BiConsumer<Runnable, Runnable> schedule, Supplier<T> supplier) {
        var result = new CompletableFuture<T>();
        var claimed = new AtomicBoolean();
        Runnable retire = () -> {
            if (claimed.compareAndSet(false, true)) result.cancel(false);
        };
        try {
            Registration ticket = scope.onClose(retire);
            result.whenComplete((value, error) -> ticket.close());
            if (!result.isDone()) schedule.accept(() -> {
                if (claimed.compareAndSet(false, true)) completeFrom(result, supplier);
            }, retire);
        } catch (RuntimeException rejection) {
            if (claimed.compareAndSet(false, true)) {
                var cancelled = new java.util.concurrent.CancellationException("Dispatch rejected before execution");
                cancelled.initCause(rejection);
                result.completeExceptionally(cancelled);
            }
        }
        return result;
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
        ScheduledTask handle = Bukkit.getGlobalRegionScheduler().runDelayed(
                owner, ignored -> finish(ref, task), delayTicks
        );
        return bind(handle, ref);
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
        ScheduledTask handle = Bukkit.getAsyncScheduler().runDelayed(
                owner, ignored -> finish(ref, task), delayMs, TimeUnit.MILLISECONDS
        );
        return bind(handle, ref);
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
            future.completeExceptionally(ex instanceof java.util.concurrent.CancellationException
                ? new java.util.concurrent.CompletionException(ex) : ex);
            if (ex instanceof Error err) throw err;
        }
    }

    private static void finish(AtomicReference<@Nullable Registration> ref, @Nullable Runnable action) {
        var registration = ref.getAndSet(FINISHED);
        if (registration == FINISHED) return;
        try {
            if (action != null) action.run();
        } finally {
            if (registration != null) registration.close();
        }
    }

    private Registration bind(ScheduledTask task, AtomicReference<@Nullable Registration> ref) {
        var registration = scope.onClose(() -> {
            ref.set(FINISHED);
            task.cancel();
        });
        if (!ref.compareAndSet(null, registration)) registration.close();
        return registration;
    }
}

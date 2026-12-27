package com.aether.gameplay.managedblock;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.engine.world.chunk.AetherChunk;
import com.aether.engine.world.chunk.AetherWorld;
import com.aether.engine.world.chunk.AetherWorldManager;
import com.aether.engine.world.chunk.ChunkKey;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Unified protection and lifecycle registry for plugin-managed blocks and timed temporary blocks,
 * storing primitive-long buckets directly on {@link AetherChunk} slots with a CRC32
 * {@link TempBlockJournal} crash-recovery snapshot.
 */
@ThreadSafe
public final class ManagedBlockService implements AutoCloseable {

    /** Callback deciding whether a player is allowed to break a managed block. */
    @FunctionalInterface
    public interface BlockBreakGuard {
        /** Returns {@code true} to allow breaking the managed block, {@code false} to cancel. */
        boolean allowBreak(Player player, Block block);
    }

    interface ChunkDispatch {
        void runAtBlock(World world, int blockX, int blockZ, Runnable task);
        ResourceScope.Registration expireAtChunk(World world, int chunkX, int chunkZ, long delayMillis, Runnable task);
    }

    private final Plugin owner;
    private final ChunkDispatch dispatch;
    private final AetherWorldManager worlds;
    private final ChunkKey<ManagedBlockBucket> bucketKey;
    private final TempBlockJournal journal;
    private final Function<String, BlockData> blockDataParser;
    private final ManagedBlockListener listener;
    private final Map<ManagedBlockBucket, AetherChunk> active = new ConcurrentHashMap<>();
    private final AtomicInteger managedCounter = new AtomicInteger();
    private final AtomicInteger tempCounter = new AtomicInteger();
    private final AtomicInteger totalTracked = new AtomicInteger();
    private final AtomicLong tokenSeq = new AtomicLong();
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ManagedBlockService(
            Plugin owner, AetherScheduler scheduler, AetherWorldManager worlds,
            @Nullable BackgroundIoExecutor io, @Nullable Path journalFile
    ) {
        this(owner, wrapScheduler(Objects.requireNonNull(scheduler, "scheduler")),
                Objects.requireNonNull(worlds, "worlds"), io, journalFile, Bukkit::createBlockData);
    }

    ManagedBlockService(
            Plugin owner, ChunkDispatch dispatch, AetherWorldManager worlds,
            @Nullable BackgroundIoExecutor io, @Nullable Path journalFile,
            Function<String, BlockData> blockDataParser
    ) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.worlds = Objects.requireNonNull(worlds, "worlds");
        this.bucketKey = worlds.keys().register(
                "aether:managed_blocks", ManagedBlockBucket::new, null, null, this::unload, true
        );
        this.journal = new TempBlockJournal(io, journalFile);
        this.blockDataParser = Objects.requireNonNull(blockDataParser, "blockDataParser");
        this.listener = new ManagedBlockListener(this);
    }

    /** Protects {@code (world, x, y, z)} from explosions, pistons, fire, fluids, and unauthorized breaks. */
    public ResourceScope.Registration protect(
            String ownerId, World world, int x, int y, int z, @Nullable BlockBreakGuard breakGuard
    ) {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(world, "world");
        ensureListenerRegistered();
        UUID worldId = world.getUID();
        long chunkKey = PackedPos.packChunk(x >> 4, z >> 4);
        long packedPos = PackedPos.packBlock(x, y, z);
        ManagedBlockBucket.ManagedEntry entry = new ManagedBlockBucket.ManagedEntry(ownerId, breakGuard);
        AetherChunk chunk;
        ManagedBlockBucket bucket;
        int putResult;
        do {
            var binding = acquireBucket(worldId, chunkKey);
            chunk = binding.chunk;
            bucket = binding.bucket;
            putResult = bucket.putManaged(packedPos, entry);
        } while (putResult < 0);
        if (putResult > 0) {
            managedCounter.incrementAndGet();
            totalTracked.incrementAndGet();
        }
        AetherChunk boundChunk = chunk;
        ManagedBlockBucket boundBucket = bucket;
        return () -> {
            if (boundBucket.removeManaged(packedPos, entry)) {
                managedCounter.decrementAndGet();
                totalTracked.decrementAndGet();
                retireIfBucketEmpty(boundChunk, boundBucket);
            }
        };
    }

    public int unprotectByOwner(String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        int removedTotal = 0;
        for (var binding : active.entrySet()) {
            AetherChunk chunk = binding.getValue();
            ManagedBlockBucket bucket = binding.getKey();
            int removed = bucket.removeByOwner(ownerId);
            if (removed > 0) {
                removedTotal += removed;
                managedCounter.addAndGet(-removed);
                totalTracked.addAndGet(-removed);
                retireIfBucketEmpty(chunk, bucket);
            }
        }
        return removedTotal;
    }

    boolean isEmpty() { return totalTracked.get() == 0; }

    @HotPath
    public boolean isProtected(UUID worldId, int x, int y, int z) {
        if (totalTracked.get() == 0) return false;
        AetherChunk chunk = worlds.findChunk(worldId, PackedPos.packChunk(x >> 4, z >> 4));
        if (chunk == null) return false;
        ManagedBlockBucket bucket = chunk.get(bucketKey);
        return bucket != null && bucket.contains(PackedPos.packBlock(x, y, z));
    }

    /** Ends when the required first block is restored, replaced or released by its world. */
    public static final class Placement {
        private final long deadline;
        private final CompletableFuture<Void> end = new CompletableFuture<>();

        private Placement(long nanos) { deadline = nanos == 0 ? 0 : System.nanoTime() + nanos; }

        public long deadlineNanos() { return deadline; }
        public boolean active() { return !end.isDone() && (deadline == 0 || deadline - System.nanoTime() > 0); }
        public CompletionStage<Void> ended() { return end.minimalCompletionStage(); }
    }

    /** The first block is required. Eligible neighbours in the same chunk share its expiry task. */
    @RegionThreadOnly
    public @Nullable Placement placeTemporary(List<Block> blocks, BlockData temporaryData, Duration lifetime) {
        Objects.requireNonNull(temporaryData, "temporaryData");
        long nanos = lifetime.toNanos();
        if (nanos < 0L || blocks.isEmpty()) throw new IllegalArgumentException("Invalid temporary placement");
        var first = blocks.getFirst();
        var world = first.getWorld();
        int cx = first.getX() >> 4, cz = first.getZ() >> 4;
        for (var block : blocks) {
            if (block.getWorld() != world || block.getX() >> 4 != cx || block.getZ() >> 4 != cz) {
                throw new IllegalArgumentException("Temporary placement crosses chunk boundary");
            }
        }
        ensureListenerRegistered();
        long key = PackedPos.packChunk(cx, cz);
        var entries = new ArrayList<ManagedBlockBucket.TempEntry>(blocks.size());
        try {
            for (var block : blocks) {
                place(block, temporaryData, key, entries);
                if (entries.isEmpty()) return null;
            }
            return trackPlacement(world, key, entries, nanos);
        } catch (RuntimeException | Error failure) {
            try {
                restoreBatch(world, key, entries);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void place(Block block, BlockData temporaryData, long chunkKey, List<ManagedBlockBucket.TempEntry> entries) {
        if (isUnreplaceable(block)) return;
        UUID worldId = block.getWorld().getUID();
        long packedPos = PackedPos.packBlock(block.getX(), block.getY(), block.getZ());
        if (journal.isPending(worldId, packedPos)) return;
        long token = tokenSeq.incrementAndGet();
        String original = block.getBlockData().getAsString();
        ManagedBlockBucket.TempComputeResult result;
        do {
            var bucket = acquireBucket(worldId, chunkKey).bucket;
            result = bucket.putTemp(packedPos, token, worldId, original);
        } while (result == null);
        entries.add(result.entry());
        if (result.replaced() != null) cancelExpiry(result.replaced());
        else {
            tempCounter.incrementAndGet();
            totalTracked.incrementAndGet();
            journal.scheduleFlush(this::snapshotLive);
        }
        block.setBlockData(temporaryData, false);
    }

    /** Immediately restores a tracked temporary block if still active. */
    @RegionThreadOnly
    public boolean restoreTemporary(World world, int x, int y, int z) {
        Objects.requireNonNull(world, "world");
        return restoreIfTokenMatches(world, PackedPos.packChunk(x >> 4, z >> 4), PackedPos.packBlock(x, y, z), 0L);
    }

    /** Replays persisted journal entries from a prior crash, deferring unloaded worlds until load. */
    public int recoverFromDisk() {
        return journal.recoverFromDisk(
                this::scheduleBlockRestore, this::ensureListenerRegistered
        );
    }

    int recoverWorld(World world) {
        return journal.recoverWorld(world, this::scheduleBlockRestore);
    }

    public int managedCount() { return managedCounter.get(); }
    public int temporaryCount() { return tempCounter.get(); }
    public int pendingRecoveryCount() { return journal.pendingCount(); }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (listenerRegistered.compareAndSet(true, false)) HandlerList.unregisterAll(listener);
        try {
            restoreAllOnShutdown();
        } finally {
            managedCounter.set(0);
            tempCounter.set(0);
            totalTracked.set(0);
            worlds.keys().unregister(bucketKey);
            journal.closeAndFlush();
        }
    }

    /** Returns {@code true} if {@code player} is permitted to break {@code block}. */
    @HotPath
    public boolean canPlayerBreak(Player player, Block block) {
        return allowPlayerBreak(Objects.requireNonNull(player, "player"), Objects.requireNonNull(block, "block"));
    }

    boolean allowPlayerBreak(Player player, Block block) {
        if (totalTracked.get() == 0) return true;
        int x = block.getX(), z = block.getZ();
        AetherChunk chunk = worlds.findChunk(block.getWorld().getUID(), PackedPos.packChunk(x >> 4, z >> 4));
        ManagedBlockBucket bucket = chunk != null ? chunk.get(bucketKey) : null;
        if (bucket == null) return true;
        ManagedBlockBucket.BreakProbe probe = bucket.probeBreak(PackedPos.packBlock(x, block.getY(), z));
        if (probe.temporary()) return false;
        return !probe.hasManaged() || (probe.guard() != null && probe.guard().allowBreak(player, block));
    }

    boolean isProtectedBlock(Block block) {
        return isProtected(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    private Placement trackPlacement(World world, long key, List<ManagedBlockBucket.TempEntry> entries, long nanos) {
        var placement = new Placement(nanos);
        ResourceScope.Registration release;
        if (nanos == 0) {
            release = () -> {};
        } else {
            long delay = Math.ceilDiv(nanos, TimeUnit.MILLISECONDS.toNanos(1));
            var handle = dispatch.expireAtChunk(world, PackedPos.chunkX(key), PackedPos.chunkZ(key), delay,
                    () -> restoreBatch(world, key, entries));
            var remaining = new AtomicInteger(entries.size());
            release = () -> {
                if (remaining.decrementAndGet() == 0) handle.close();
            };
        }
        var chunk = worlds.findChunk(world.getUID(), key);
        var bucket = chunk == null ? null : chunk.get(bucketKey);
        for (var entry : entries) {
            entry.expiryTask().set(entry == entries.getFirst() ? () -> {
                release.close();
                placement.end.complete(null);
            } : release);
            if (bucket == null || bucket.currentTemp(entry.packedPos()) != entry) cancelExpiry(entry);
        }
        return placement;
    }

    private void restoreBatch(World world, long key, List<ManagedBlockBucket.TempEntry> entries) {
        RuntimeException failed = null;
        for (var entry : entries) {
            try {
                restoreIfTokenMatches(world, key, entry.packedPos(), entry.token());
            } catch (RuntimeException error) {
                if (failed == null) failed = error;
                else if (failed != error) failed.addSuppressed(error);
            }
        }
        if (failed != null) throw failed;
    }

    private boolean restoreIfTokenMatches(World world, long chunkKey, long packedPos, long expectedToken) {
        AetherChunk chunk = worlds.findChunk(world.getUID(), chunkKey);
        ManagedBlockBucket bucket = chunk != null ? chunk.get(bucketKey) : null;
        var entry = bucket == null ? null : bucket.currentTemp(packedPos);
        if (entry == null || (expectedToken != 0L && entry.token() != expectedToken)) return false;
        // Leave the original in the live snapshot until the region write is acknowledged.
        world.getBlockAt(PackedPos.blockX(packedPos), PackedPos.blockY(packedPos), PackedPos.blockZ(packedPos))
                .setBlockData(blockDataParser.apply(entry.originalData()), false);
        if (bucket.removeTemp(packedPos, entry.token()) == null) return false;
        tempCounter.decrementAndGet();
        totalTracked.decrementAndGet();
        cancelExpiry(entry);
        retireIfBucketEmpty(chunk, bucket);
        journal.scheduleFlush(this::snapshotLive);
        return true;
    }

    private void unload(ManagedBlockBucket bucket) {
        List<ManagedBlockBucket.TempEntry> drained = new ArrayList<>();
        int count;
        synchronized (bucket) {
            count = bucket.drainTempAndClearAll(drained);
            for (var entry : drained) {
                journal.deferBlock(new TempBlockJournal.SavedBlock(entry.worldId(), entry.packedPos(), entry.originalData()));
            }
            active.remove(bucket);
        }
        managedCounter.addAndGet(drained.size() - count);
        tempCounter.addAndGet(-drained.size());
        totalTracked.addAndGet(-count);
        for (var entry : drained) cancelExpiry(entry);
    }

    private void restoreAllOnShutdown() {
        for (var bucket : List.copyOf(active.keySet())) unload(bucket);
        if (Bukkit.getServer() == null) return;
        for (var world : Bukkit.getWorlds()) journal.recoverWorld(world, this::scheduleBlockRestore);
    }

    private record Binding(AetherChunk chunk, ManagedBlockBucket bucket) {}

    private Binding acquireBucket(UUID worldId, long chunkKey) {
        AetherWorld world = worlds.world(worldId);
        while (true) {
            AetherChunk chunk = world.getOrCreateChunk(chunkKey);
            synchronized (chunk) {
                if (chunk.isUnloaded()) continue;
                var bucket = chunk.getOrCreate(bucketKey);
                active.putIfAbsent(bucket, chunk);
                return new Binding(chunk, bucket);
            }
        }
    }

    private void retireIfBucketEmpty(AetherChunk chunk, ManagedBlockBucket bucket) {
        if (!bucket.isEmpty()) return;
        synchronized (chunk) {
            if (chunk.isUnloaded() || chunk.get(bucketKey) != bucket || !bucket.tryRetireIfEmpty()) return;
            active.remove(bucket);
            chunk.remove(bucketKey);
        }
        AetherWorld world = worlds.findWorld(chunk.worldId());
        if (world != null) world.retireIfEmpty(chunk);
    }

    private List<TempBlockJournal.SavedBlock> snapshotLive() {
        List<TempBlockJournal.SavedBlock> out = new ArrayList<>();
        for (var bucket : active.keySet()) bucket.collectTempSnapshots(out);
        return out;
    }

    private void scheduleBlockRestore(World world, TempBlockJournal.SavedBlock entry) {
        dispatch.runAtBlock(world, entry.x(), entry.z(), () -> {
            try {
                world.getBlockAt(entry.x(), entry.y(), entry.z())
                        .setBlockData(blockDataParser.apply(entry.blockData()), false);
            } catch (RuntimeException | Error failure) {
                journal.failed(entry);
                throw failure;
            }
            journal.restored(entry, this::snapshotLive);
        });
    }

    private void ensureListenerRegistered() {
        if (Bukkit.getServer() != null && listenerRegistered.compareAndSet(false, true)) {
            Bukkit.getPluginManager().registerEvents(listener, owner);
        }
    }

    private static ChunkDispatch wrapScheduler(AetherScheduler scheduler) {
        return new ChunkDispatch() {
            @Override public void runAtBlock(World w, int bx, int bz, Runnable t) { scheduler.runAtBlock(w, bx, bz, t); }
            @Override public ResourceScope.Registration expireAtChunk(World w, int cx, int cz, long millis, Runnable restore) {
                return scheduler.runAsyncDelayed(millis, () -> scheduler.runAtChunk(w, cx, cz, restore));
            }
        };
    }

    private static boolean isUnreplaceable(Block block) {
        Material type = block.getType();
        if (type == Material.AIR || type == Material.CAVE_AIR || type == Material.VOID_AIR) return false;
        if (Bukkit.getServer() != null && type.getHardness() < 0.0F) return true;
        switch (type) {
            case BEDROCK, BARRIER, END_PORTAL_FRAME, END_PORTAL, NETHER_PORTAL, END_GATEWAY -> { return true; }
            default -> {}
        }
        return Bukkit.getServer() != null
                ? SpatialProbe.hasBlockEntityIfLoaded(block.getWorld(), block.getX(), block.getY(), block.getZ())
                : block.getState() instanceof TileState;
    }

    private static void cancelExpiry(ManagedBlockBucket.TempEntry entry) {
        ResourceScope.Registration reg = entry.expiryTask().getAndSet(null);
        if (reg != null) reg.close();
    }
}

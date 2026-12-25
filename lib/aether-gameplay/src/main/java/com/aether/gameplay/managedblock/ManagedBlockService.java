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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
        ResourceScope.Registration runAtChunkDelayed(World world, int chunkX, int chunkZ, long delayTicks, Runnable task);
    }

    private final Plugin owner;
    private final ChunkDispatch dispatch;
    private final AetherWorldManager worlds;
    private final ChunkKey<ManagedBlockBucket> bucketKey;
    private final TempBlockJournal journal;
    private final Function<String, BlockData> blockDataParser;
    private final ManagedBlockListener listener;
    private final Set<AetherChunk> activeChunks = ConcurrentHashMap.newKeySet();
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
                "aether:managed_blocks", ManagedBlockBucket::new, null, null, null, true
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
            chunk = acquireBucketChunk(worldId, chunkKey);
            bucket = Objects.requireNonNull(chunk.get(bucketKey));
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
        for (AetherChunk chunk : List.copyOf(activeChunks)) {
            ManagedBlockBucket bucket = chunk.get(bucketKey);
            if (bucket == null) {
                activeChunks.remove(chunk);
                continue;
            }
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

    /** Replaces {@code block} with {@code temporaryData} for {@code durationTicks} (or until restored). */
    @RegionThreadOnly
    public long placeTemporary(Block block, BlockData temporaryData, long durationTicks) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(temporaryData, "temporaryData");
        if (durationTicks < 0L) {
            throw new IllegalArgumentException("durationTicks must be >= 0: " + durationTicks);
        }
        if (isUnreplaceable(block)) return 0L;
        ensureListenerRegistered();
        World world = block.getWorld();
        UUID worldId = world.getUID();
        int x = block.getX(), y = block.getY(), z = block.getZ();
        long chunkKey = PackedPos.packChunk(x >> 4, z >> 4), packedPos = PackedPos.packBlock(x, y, z);
        long token = tokenSeq.incrementAndGet();
        List<ManagedBlockBucket.TempEntry> replaced = new ArrayList<>(1);
        String original = block.getBlockData().getAsString();
        AetherChunk chunk;
        ManagedBlockBucket bucket;
        ManagedBlockBucket.TempComputeResult result;
        do {
            replaced.clear();
            chunk = acquireBucketChunk(worldId, chunkKey);
            bucket = Objects.requireNonNull(chunk.get(bucketKey));
            result = bucket.putTemp(packedPos, token, worldId, original, replaced);
        } while (result == null);
        for (int i = 0; i < replaced.size(); i++) cancelExpiry(replaced.get(i));
        if (result.newlyTracked()) {
            tempCounter.incrementAndGet();
            totalTracked.incrementAndGet();
            journal.scheduleFlush(this::snapshotLive);
        }
        block.setBlockData(temporaryData, false);
        if (durationTicks > 0L) scheduleExpiry(world, chunk, bucket, result.entry(), durationTicks);
        return token;
    }

    /** Immediately restores a tracked temporary block if still active. */
    @RegionThreadOnly
    public boolean restoreTemporary(World world, int x, int y, int z) {
        Objects.requireNonNull(world, "world");
        AetherChunk chunk = worlds.findChunk(world.getUID(), PackedPos.packChunk(x >> 4, z >> 4));
        ManagedBlockBucket bucket = chunk != null ? chunk.get(bucketKey) : null;
        ManagedBlockBucket.TempEntry removed = bucket != null ? bucket.removeTemp(PackedPos.packBlock(x, y, z), 0L) : null;
        if (removed == null) return false;
        finishTempRemoval(world, chunk, bucket, removed);
        return true;
    }

    /** Replays persisted journal entries from a prior crash, deferring unloaded worlds until load. */
    public int recoverFromDisk() {
        return journal.recoverFromDisk(
                this::scheduleBlockRestore, this::ensureListenerRegistered, this::snapshotLive
        );
    }

    int recoverWorld(World world) {
        return journal.recoverWorld(world, this::scheduleBlockRestore, this::snapshotLive);
    }

    public int managedCount() { return managedCounter.get(); }
    public int temporaryCount() { return tempCounter.get(); }
    public int pendingRecoveryCount() { return journal.pendingCount(); }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (listenerRegistered.compareAndSet(true, false)) HandlerList.unregisterAll(listener);
        restoreAllOnShutdown();
        managedCounter.set(0);
        tempCounter.set(0);
        totalTracked.set(0);
        activeChunks.clear();
        worlds.keys().unregister(bucketKey);
        journal.closeAndFlush();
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

    boolean restoreByTokenForTest(World world, int x, int y, int z, long expectedToken) {
        return restoreIfTokenMatches(world, PackedPos.packChunk(x >> 4, z >> 4), PackedPos.packBlock(x, y, z), expectedToken);
    }

    private void scheduleExpiry(
            World world, AetherChunk chunk, ManagedBlockBucket bucket,
            ManagedBlockBucket.TempEntry entry, long durationTicks
    ) {
        ResourceScope.Registration reg = dispatch.runAtChunkDelayed(
                world, chunk.chunkX(), chunk.chunkZ(), durationTicks,
                () -> restoreIfTokenMatches(world, chunk.chunkKey(), entry.packedPos(), entry.token())
        );
        entry.expiryTask().set(reg);
        if (!bucket.isCurrentTemp(entry.packedPos(), entry)) reg.close();
    }

    private boolean restoreIfTokenMatches(World world, long chunkKey, long packedPos, long expectedToken) {
        AetherChunk chunk = worlds.findChunk(world.getUID(), chunkKey);
        ManagedBlockBucket bucket = chunk != null ? chunk.get(bucketKey) : null;
        ManagedBlockBucket.TempEntry removed = bucket != null ? bucket.removeTemp(packedPos, expectedToken) : null;
        if (removed == null) return false;
        finishTempRemoval(world, chunk, bucket, removed);
        return true;
    }

    private void finishTempRemoval(
            World world, AetherChunk chunk, ManagedBlockBucket bucket, ManagedBlockBucket.TempEntry removed
    ) {
        tempCounter.decrementAndGet();
        totalTracked.decrementAndGet();
        cancelExpiry(removed);
        retireIfBucketEmpty(chunk, bucket);
        long pos = removed.packedPos();
        world.getBlockAt(PackedPos.blockX(pos), PackedPos.blockY(pos), PackedPos.blockZ(pos))
                .setBlockData(blockDataParser.apply(removed.originalData()), false);
        journal.scheduleFlush(this::snapshotLive);
    }

    private void restoreAllOnShutdown() {
        List<ManagedBlockBucket.TempEntry> drained = new ArrayList<>();
        for (AetherChunk chunk : List.copyOf(activeChunks)) {
            ManagedBlockBucket bucket = chunk.get(bucketKey);
            if (bucket != null) bucket.drainTempAndClearAll(drained);
        }
        for (ManagedBlockBucket.TempEntry entry : drained) {
            cancelExpiry(entry);
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(entry.worldId()) : null;
            if (world == null) {
                journal.deferBlock(new TempBlockJournal.SavedBlock(entry.worldId(), entry.packedPos(), entry.originalData()));
                continue;
            }
            long pos = entry.packedPos();
            int x = PackedPos.blockX(pos), y = PackedPos.blockY(pos), z = PackedPos.blockZ(pos);
            Runnable restore = () -> world.getBlockAt(x, y, z)
                    .setBlockData(blockDataParser.apply(entry.originalData()), false);
            if (Bukkit.isOwnedByCurrentRegion(world, x, y, z)) restore.run();
            else dispatch.runAtBlock(world, x, z, restore);
        }
    }

    private AetherChunk acquireBucketChunk(UUID worldId, long chunkKey) {
        AetherWorld world = worlds.world(worldId);
        while (true) {
            AetherChunk chunk = world.getOrCreateChunk(chunkKey);
            try {
                chunk.getOrCreate(bucketKey);
                activeChunks.add(chunk);
                if (!chunk.isUnloaded()) return chunk;
                activeChunks.remove(chunk);
            } catch (IllegalStateException unloadedRace) {
                activeChunks.remove(chunk);
            }
        }
    }

    private void retireIfBucketEmpty(AetherChunk chunk, ManagedBlockBucket bucket) {
        if (!bucket.isEmpty() || !bucket.tryRetireIfEmpty()) return;
        activeChunks.remove(chunk);
        chunk.remove(bucketKey);
        AetherWorld world = worlds.findWorld(chunk.worldId());
        if (world != null) world.retireIfEmpty(chunk);
    }

    private List<TempBlockJournal.SavedBlock> snapshotLive() {
        List<TempBlockJournal.SavedBlock> out = new ArrayList<>();
        for (AetherChunk chunk : activeChunks) {
            ManagedBlockBucket bucket = chunk.get(bucketKey);
            if (bucket != null) bucket.collectTempSnapshots(out);
        }
        return out;
    }

    private void scheduleBlockRestore(World world, TempBlockJournal.SavedBlock entry) {
        dispatch.runAtBlock(world, entry.x(), entry.z(), () ->
                world.getBlockAt(entry.x(), entry.y(), entry.z())
                        .setBlockData(blockDataParser.apply(entry.blockData()), false));
    }

    private void ensureListenerRegistered() {
        if (Bukkit.getServer() != null && listenerRegistered.compareAndSet(false, true)) {
            Bukkit.getPluginManager().registerEvents(listener, owner);
        }
    }

    private static ChunkDispatch wrapScheduler(AetherScheduler scheduler) {
        return new ChunkDispatch() {
            @Override public void runAtBlock(World w, int bx, int bz, Runnable t) { scheduler.runAtBlock(w, bx, bz, t); }
            @Override public ResourceScope.Registration runAtChunkDelayed(World w, int cx, int cz, long d, Runnable t) {
                return scheduler.runAtChunkDelayed(w, cx, cz, d, t);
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

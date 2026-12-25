package com.aether.gameplay.managedblock;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.spatial.SpatialProbe;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Unified protection &amp; lifecycle registry for plugin-managed blocks (e.g. chests, minions, shops)
 * and timed temporary blocks (e.g. skill ice walls/barriers) with primitive chunk presence
 * filtering on high-frequency Bukkit events, monotonic overlap tokens, and crash recovery.
 */
@ThreadSafe
public final class ManagedBlockService implements AutoCloseable {

    private static final int CHUNK_FILTER_MASK = 4_095;

    /** Callback deciding whether a player is allowed to break a managed block. */
    @FunctionalInterface
    public interface BlockBreakGuard {
        /** Returns {@code true} to allow the player to break the managed block, {@code false} to cancel. */
        boolean allowBreak(Player player, Block block);
    }

    interface ChunkDispatch {
        void runAtBlock(World world, int blockX, int blockZ, Runnable task);
        ResourceScope.Registration runAtChunkDelayed(World world, int chunkX, int chunkZ, long delayTicks, Runnable task);
    }

    private record WorldBlockKey(UUID worldId, long packedPos) {}
    private record ManagedEntry(String ownerId, int chunkBucket, @Nullable BlockBreakGuard breakGuard) {}
    private record TempEntry(
            long token, UUID worldId, int x, int y, int z, String originalData,
            AtomicReference<ResourceScope.@Nullable Registration> expiryTask
    ) {}

    private final Plugin owner;
    private final ChunkDispatch dispatch;
    private final @Nullable BackgroundIoExecutor io;
    private final @Nullable Path journalFile;
    private final Function<String, BlockData> blockDataParser;
    private final ManagedBlockListener listener;
    private final ConcurrentHashMap<WorldBlockKey, ManagedEntry> managedBlocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<WorldBlockKey, TempEntry> tempBlocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, List<TempBlockJournal.SavedBlock>> pendingRecovery = new ConcurrentHashMap<>();
    private final AtomicIntegerArray chunkPresence = new AtomicIntegerArray(CHUNK_FILTER_MASK + 1);
    private final AtomicInteger totalTracked = new AtomicInteger();
    private final AtomicLong tokenSeq = new AtomicLong();
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
    private final AtomicBoolean journalDirty = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object journalLock = new Object();

    public ManagedBlockService(Plugin owner, AetherScheduler scheduler, @Nullable BackgroundIoExecutor io, @Nullable Path journalFile) {
        this(owner, wrapScheduler(Objects.requireNonNull(scheduler, "scheduler")), io, journalFile, Bukkit::createBlockData);
    }

    ManagedBlockService(
            Plugin owner, ChunkDispatch dispatch, @Nullable BackgroundIoExecutor io,
            @Nullable Path journalFile, Function<String, BlockData> blockDataParser
    ) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.io = io;
        this.journalFile = journalFile;
        this.blockDataParser = Objects.requireNonNull(blockDataParser, "blockDataParser");
        this.listener = new ManagedBlockListener(this);
    }

    private static ChunkDispatch wrapScheduler(AetherScheduler scheduler) {
        return new ChunkDispatch() {
            @Override public void runAtBlock(World w, int bx, int bz, Runnable t) { scheduler.runAtBlock(w, bx, bz, t); }
            @Override public ResourceScope.Registration runAtChunkDelayed(World w, int cx, int cz, long d, Runnable t) {
                return scheduler.runAtChunkDelayed(w, cx, cz, d, t);
            }
        };
    }

    /** Protects {@code (world, x, y, z)} from explosions, pistons, fire, fluids, and unauthorized breaks. */
    public ResourceScope.Registration protect(
            String ownerId, World world, int x, int y, int z, @Nullable BlockBreakGuard breakGuard
    ) {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(world, "world");
        ensureListenerRegistered();
        UUID worldId = world.getUID();
        int bucket = chunkBucket(worldId, x, z);
        WorldBlockKey key = keyOf(worldId, x, y, z);
        ManagedEntry entry = new ManagedEntry(ownerId, bucket, breakGuard);
        if (managedBlocks.put(key, entry) == null) {
            chunkPresence.incrementAndGet(bucket);
            totalTracked.incrementAndGet();
        }
        return () -> {
            if (managedBlocks.remove(key, entry)) {
                chunkPresence.decrementAndGet(bucket);
                totalTracked.decrementAndGet();
            }
        };
    }

    public int unprotectByOwner(String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        int[] count = {0};
        managedBlocks.entrySet().removeIf(e -> {
            if (!ownerId.equals(e.getValue().ownerId())) return false;
            chunkPresence.decrementAndGet(e.getValue().chunkBucket());
            totalTracked.decrementAndGet();
            count[0]++;
            return true;
        });
        return count[0];
    }

    boolean isEmpty() {
        return totalTracked.get() == 0;
    }

    @HotPath
    public boolean isProtected(UUID worldId, int x, int y, int z) {
        if (chunkPresence.get(chunkBucket(worldId, x, z)) <= 0) return false;
        WorldBlockKey key = keyOf(worldId, x, y, z);
        return managedBlocks.containsKey(key) || tempBlocks.containsKey(key);
    }

    /**
     * Replaces {@code block} with {@code temporaryData} for {@code durationTicks} (or until manually restored
     * if {@code durationTicks <= 0}). Rejects unbreakable blocks ({@code hardness < 0}) and {@link TileState}
     * containers by returning {@code 0L}. Preserves the very first original block data across overlaps.
     */
    @RegionThreadOnly
    public long placeTemporary(Block block, BlockData temporaryData, long durationTicks) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(temporaryData, "temporaryData");
        if (isUnreplaceable(block)) return 0L;
        ensureListenerRegistered();
        World world = block.getWorld();
        int x = block.getX(), y = block.getY(), z = block.getZ();
        WorldBlockKey key = keyOf(world.getUID(), x, y, z);
        long token = tokenSeq.incrementAndGet();
        boolean[] newlyTracked = {false};
        TempEntry next = tempBlocks.compute(key, (ignored, existing) -> {
            if (existing != null) {
                cancelExpiry(existing);
                return new TempEntry(token, world.getUID(), x, y, z, existing.originalData(), new AtomicReference<>());
            }
            newlyTracked[0] = true;
            return new TempEntry(token, world.getUID(), x, y, z, block.getBlockData().getAsString(), new AtomicReference<>());
        });
        if (newlyTracked[0]) {
            bumpChunk(world.getUID(), x, z, 1);
            totalTracked.incrementAndGet();
        }
        block.setBlockData(temporaryData, false);
        if (durationTicks > 0L) {
            ResourceScope.Registration reg = dispatch.runAtChunkDelayed(
                    world, x >> 4, z >> 4, durationTicks, () -> restoreIfTokenMatches(key, world, token)
            );
            next.expiryTask().set(reg);
            if (tempBlocks.get(key) != next) reg.close();
        }
        scheduleJournalFlush();
        return token;
    }

    /** Immediately restores a tracked temporary block if still active (returns {@code true} if restored). */
    @RegionThreadOnly
    public boolean restoreTemporary(World world, int x, int y, int z) {
        Objects.requireNonNull(world, "world");
        WorldBlockKey key = keyOf(world.getUID(), x, y, z);
        TempEntry removed = tempBlocks.remove(key);
        if (removed == null) return false;
        bumpChunk(world.getUID(), x, z, -1);
        totalTracked.decrementAndGet();
        cancelExpiry(removed);
        world.getBlockAt(x, y, z).setBlockData(blockDataParser.apply(removed.originalData()), false);
        scheduleJournalFlush();
        return true;
    }

    /**
     * Restores temporary blocks persisted in {@code journalFile} from a previous server crash.
     * Worlds already loaded are restored immediately; unloaded worlds are queued and restored on
     * {@code WorldLoadEvent} so {@code load: STARTUP} plugins never lose crash-recovery entries.
     */
    public int recoverFromDisk() {
        if (journalFile == null) return 0;
        List<TempBlockJournal.SavedBlock> saved = TempBlockJournal.read(journalFile);
        if (saved.isEmpty()) return 0;
        int scheduled = 0;
        for (TempBlockJournal.SavedBlock entry : saved) {
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(entry.worldId()) : null;
            if (world != null) {
                scheduleBlockRestore(world, entry);
                scheduled++;
            } else {
                pendingRecovery.compute(entry.worldId(), (ignored, list) -> appendPending(list, entry));
            }
        }
        if (pendingRecovery.isEmpty() && tempBlocks.isEmpty()) {
            AtomicFiles.deleteQuietly(journalFile);
        } else {
            ensureListenerRegistered();
            scheduleJournalFlush();
        }
        return scheduled;
    }

    int recoverWorld(World world) {
        List<TempBlockJournal.SavedBlock> entries = pendingRecovery.remove(world.getUID());
        if (entries == null || entries.isEmpty()) return 0;
        for (int i = 0, n = entries.size(); i < n; i++) {
            scheduleBlockRestore(world, entries.get(i));
        }
        syncJournalAfterRecovery();
        return entries.size();
    }

    public int managedCount() { return managedBlocks.size(); }
    public int temporaryCount() { return tempBlocks.size(); }
    public int pendingRecoveryCount() {
        int total = 0;
        for (List<TempBlockJournal.SavedBlock> list : pendingRecovery.values()) total += list.size();
        return total;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (listenerRegistered.compareAndSet(true, false)) {
            HandlerList.unregisterAll(listener);
        }
        restoreAllOnShutdown();
        managedBlocks.clear();
        totalTracked.set(0);
        for (int i = 0; i <= CHUNK_FILTER_MASK; i++) chunkPresence.set(i, 0);
        synchronized (journalLock) {
            if (journalFile != null) {
                if (pendingRecovery.isEmpty()) AtomicFiles.deleteQuietly(journalFile);
                else writeJournalLocked();
            }
            pendingRecovery.clear();
        }
    }

    /** Returns {@code true} if {@code player} is permitted to break {@code block}. */
    @HotPath
    public boolean canPlayerBreak(Player player, Block block) {
        return allowPlayerBreak(Objects.requireNonNull(player, "player"), Objects.requireNonNull(block, "block"));
    }

    boolean allowPlayerBreak(Player player, Block block) {
        UUID worldId = block.getWorld().getUID();
        int x = block.getX(), z = block.getZ();
        if (chunkPresence.get(chunkBucket(worldId, x, z)) <= 0) return true;
        WorldBlockKey key = keyOf(worldId, x, block.getY(), z);
        if (tempBlocks.containsKey(key)) return false;
        ManagedEntry entry = managedBlocks.get(key);
        return entry == null || (entry.breakGuard() != null && entry.breakGuard().allowBreak(player, block));
    }

    boolean isProtectedBlock(Block block) { return isProtected(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ()); }

    boolean restoreIfTokenMatches(WorldBlockKey key, World world, long expectedToken) {
        TempEntry current = tempBlocks.get(key);
        if (current == null || current.token() != expectedToken || !tempBlocks.remove(key, current)) return false;
        bumpChunk(current.worldId(), current.x(), current.z(), -1);
        totalTracked.decrementAndGet();
        world.getBlockAt(current.x(), current.y(), current.z()).setBlockData(blockDataParser.apply(current.originalData()), false);
        scheduleJournalFlush();
        return true;
    }

    boolean restoreByTokenForTest(World world, int x, int y, int z, long expectedToken) {
        return restoreIfTokenMatches(keyOf(world.getUID(), x, y, z), world, expectedToken);
    }

    private void restoreAllOnShutdown() {
        List<TempEntry> snapshot = new ArrayList<>(tempBlocks.values());
        tempBlocks.clear();
        for (TempEntry entry : snapshot) {
            cancelExpiry(entry);
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(entry.worldId()) : null;
            if (world == null) {
                TempBlockJournal.SavedBlock deferred = new TempBlockJournal.SavedBlock(
                        entry.worldId(), entry.x(), entry.y(), entry.z(), entry.originalData()
                );
                pendingRecovery.compute(entry.worldId(), (ignored, list) -> appendPending(list, deferred));
                continue;
            }
            Runnable restore = () -> world.getBlockAt(entry.x(), entry.y(), entry.z())
                    .setBlockData(blockDataParser.apply(entry.originalData()), false);
            if (Bukkit.isOwnedByCurrentRegion(world, entry.x(), entry.y(), entry.z())) restore.run();
            else dispatch.runAtBlock(world, entry.x(), entry.z(), restore);
        }
    }

    private void scheduleJournalFlush() {
        if (closed.get() || journalFile == null) return;
        if (io == null) {
            flushJournalNow();
            return;
        }
        if (journalDirty.compareAndSet(false, true)) {
            io.execute(() -> {
                while (journalDirty.getAndSet(false)) {
                    if (closed.get()) return;
                    flushJournalNow();
                }
            });
        }
    }

    private void flushJournalNow() {
        synchronized (journalLock) {
            if (closed.get() || journalFile == null) return;
            writeJournalLocked();
        }
    }

    private void writeJournalLocked() {
        if (journalFile == null) return;
        List<TempBlockJournal.SavedBlock> snapshot = new ArrayList<>(tempBlocks.size() + pendingRecoveryCount());
        for (TempEntry e : tempBlocks.values()) {
            snapshot.add(new TempBlockJournal.SavedBlock(e.worldId(), e.x(), e.y(), e.z(), e.originalData()));
        }
        for (List<TempBlockJournal.SavedBlock> deferred : pendingRecovery.values()) {
            snapshot.addAll(deferred);
        }
        TempBlockJournal.write(journalFile, snapshot);
    }

    private void scheduleBlockRestore(World world, TempBlockJournal.SavedBlock entry) {
        dispatch.runAtBlock(world, entry.x(), entry.z(), () ->
                world.getBlockAt(entry.x(), entry.y(), entry.z())
                        .setBlockData(blockDataParser.apply(entry.blockData()), false));
    }

    private void syncJournalAfterRecovery() {
        if (journalFile == null) return;
        if (pendingRecovery.isEmpty() && tempBlocks.isEmpty()) AtomicFiles.deleteQuietly(journalFile);
        else scheduleJournalFlush();
    }

    private static List<TempBlockJournal.SavedBlock> appendPending(
            @Nullable List<TempBlockJournal.SavedBlock> existing, TempBlockJournal.SavedBlock entry
    ) {
        List<TempBlockJournal.SavedBlock> next = existing == null ? new ArrayList<>(4) : new ArrayList<>(existing.size() + 1);
        if (existing != null) next.addAll(existing);
        next.add(entry);
        return List.copyOf(next);
    }

    private void ensureListenerRegistered() {
        if (Bukkit.getServer() != null && listenerRegistered.compareAndSet(false, true)) {
            Bukkit.getPluginManager().registerEvents(listener, owner);
        }
    }

    private static boolean isUnreplaceable(Block block) {
        Material type = block.getType();
        if (type == Material.AIR || type == Material.CAVE_AIR || type == Material.VOID_AIR) return false;
        if (Bukkit.getServer() != null && type.getHardness() < 0.0F) return true;
        switch (type) {
            case BEDROCK, BARRIER, END_PORTAL_FRAME, END_PORTAL, NETHER_PORTAL, END_GATEWAY -> {
                return true;
            }
            default -> {}
        }
        return Bukkit.getServer() != null
                ? SpatialProbe.hasBlockEntityIfLoaded(block.getWorld(), block.getX(), block.getY(), block.getZ())
                : block.getState() instanceof TileState;
    }

    private static void cancelExpiry(TempEntry entry) {
        ResourceScope.Registration reg = entry.expiryTask().getAndSet(null);
        if (reg != null) reg.close();
    }

    private void bumpChunk(UUID worldId, int x, int z, int delta) { chunkPresence.addAndGet(chunkBucket(worldId, x, z), delta); }

    private static int chunkBucket(UUID worldId, int blockX, int blockZ) {
        int h = worldId.hashCode() ^ ((blockX >> 4) * 73856093) ^ ((blockZ >> 4) * 19349663);
        return (h ^ (h >>> 16)) & CHUNK_FILTER_MASK;
    }

    private static WorldBlockKey keyOf(UUID worldId, int x, int y, int z) { return new WorldBlockKey(worldId, PackedPos.packBlock(x, y, z)); }
}

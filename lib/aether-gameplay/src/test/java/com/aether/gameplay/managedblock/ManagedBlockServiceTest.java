package com.aether.gameplay.managedblock;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.item.ContainerPolicy;
import com.aether.engine.item.InventoryProvider;
import com.aether.engine.world.chunk.AetherWorldManager;
import org.bukkit.ExplosionResult;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ManagedBlockService}, {@link ManagedBlockListener}, {@code AetherChunk} attachment
 * lifecycle, and {@link TempBlockJournal} crash recovery.
 */
final class ManagedBlockServiceTest {

    @Test
    void worldUnloadDefersOriginalUntilTheRegionRestoresIt(@TempDir Path dir) {
        UUID id = UUID.randomUUID();
        var ref = new AtomicReference<Block>();
        var world = stubWorld(id, "world", ref);
        var state = new AtomicReference<>(stubBlockData("minecraft:stone"));
        var block = stubBlock(world, 10, 64, 20, Material.STONE, state, false);
        ref.set(block);
        var expiries = new ArrayList<Runnable>();
        var file = dir.resolve("unload.bin");
        try (var worlds = new AetherWorldManager();
             var service = new ManagedBlockService(stubPlugin(), stubDispatch(expiries), worlds, null, file,
                     ManagedBlockServiceTest::stubBlockData)) {
            service.protect("test", world, 11, 64, 20, null);
            var placement = service.placeTemporary(List.of(block), stubBlockData("minecraft:ice"), Duration.ofSeconds(30));
            assertTrue(placement.active());
            assertTrue(placement.deadlineNanos() - System.nanoTime() > 0);
            worlds.unloadWorld(id);
            assertFalse(placement.active());
            assertTrue(placement.ended().toCompletableFuture().isDone());
            assertEquals(0, service.managedCount());
            assertEquals(0, service.temporaryCount());
            assertEquals(1, service.pendingRecoveryCount());
            assertTrue(expiries.isEmpty());
            assertNull(service.placeTemporary(List.of(block), stubBlockData("minecraft:sand"), Duration.ZERO));
            assertEquals(1, service.recoverWorld(world));
            assertEquals("minecraft:stone", state.get().getAsString());
            service.placeTemporary(List.of(block), stubBlockData("minecraft:ice"), Duration.ofMillis(500));
            worlds.unloadWorld(id);
        }
        assertEquals("minecraft:stone", TempBlockJournal.read(file).getFirst().blockData());
    }

    @Test
    void customOpenKeepsExtractionIndependentAndUnpublishReservesBothHalves() {
        var id = UUID.randomUUID();
        var world = stubWorld(id, "world", new AtomicReference<>());
        var player = stubPlayer(UUID.randomUUID(), world);
        var opens = new java.util.concurrent.atomic.AtomicInteger();
        var control = new ContainerControl(InventoryProvider.Vanilla.INSTANCE,
                ContainerPolicy.Flow.BOTH,
                (ContainerInteraction.Custom) (actor, block, container) -> {
                    assertSame(player, actor);
                    opens.incrementAndGet();
                }, null);
        try (var worlds = new AetherWorldManager();
             var service = new ManagedBlockService(stubPlugin(), stubDispatch(new ArrayList<>()),
                     worlds, null, null, ManagedBlockServiceTest::stubBlockData)) {
            var listener = new ManagedBlockListener(service);
            var left = com.aether.core.spatial.PackedPos.packBlock(15, 64, 0);
            var right = com.aether.core.spatial.PackedPos.packBlock(16, 64, 0);
            var first = service.manageContainer("test:stock", world, left, control);
            var second = service.manageContainer("test:stock", world, right, control);
            var group = service.publishContainers("test:stock");
            var block = stubBlock(world, 16, 64, 0, Material.CHEST,
                    new AtomicReference<>(stubBlockData("minecraft:chest")), true);
            var click = new org.bukkit.event.player.PlayerInteractEvent(player, org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK,
                    null, block, org.bukkit.block.BlockFace.UP, org.bukkit.inventory.EquipmentSlot.HAND);
            listener.click(click);
            assertEquals(org.bukkit.event.Event.Result.DENY, click.useInteractedBlock());
            assertEquals(1, opens.get());
            assertSame(ContainerPolicy.Flow.BOTH, control.automation().flow());
            group.close();
            first.close();
            second.close();
            assertEquals(ContainerPolicy.Flow.CLOSED, control.automation().flow());
            assertFalse(service.canPlayerBreak(player, block));
            assertThrows(IllegalStateException.class, () -> service.manageContainer("other:stock", world, left, control));
            service.manageContainer("test:stock", world, left, control);
            service.manageContainer("test:stock", world, right, control);
            assertEquals(2, service.managedCount());
        }
    }

    @Test void closedAutomationDoesNotDisableCustomOpenAndDenyDoesNotDisableExtraction() {
        var id = UUID.randomUUID();
        var world = stubWorld(id, "world", new AtomicReference<>());
        var player = stubPlayer(UUID.randomUUID(), world);
        var block = stubBlock(world, 15, 64, 0, Material.CHEST,
                new AtomicReference<>(stubBlockData("minecraft:chest")), true);
        var opened = new AtomicReference<ContainerControl>();
        InventoryProvider.Custom custom = part -> {
            throw new AssertionError("UI dispatch cannot resolve a provider");
        };
        var click = new ContainerControl(custom, ContainerPolicy.Flow.CLOSED,
                (ContainerInteraction.Custom) (p, part, access) -> opened.set(access), null);
        var deny = new ContainerControl(custom, ContainerPolicy.Flow.OUTPUT,
                ContainerInteraction.Standard.DENY, null);
        click.open(player, block);
        assertSame(click, opened.getAndSet(null));
        deny.open(player, block);
        assertNull(opened.get());
        assertSame(ContainerPolicy.Flow.OUTPUT, deny.automation().flow());
        click.automation().update(ContainerPolicy.Flow.OUTPUT);
        assertNotSame(click.automation(), deny.automation());
        click.open(player, block);
        assertSame(click, opened.getAndSet(null));
        click.suspend();
        assertTrue(click.suspended());
        assertSame(ContainerPolicy.Flow.CLOSED, click.automation().flow());
        click.open(player, block);
        assertNull(opened.get());
        assertSame(ContainerPolicy.Flow.OUTPUT, deny.automation().flow());
    }

    @Test
    void exclusiveContainerGuardsSurviveChunkUnloadAndSeparateHeight() {
        var id = UUID.randomUUID();
        var world = stubWorld(id, "world", new AtomicReference<>());
        try (var worlds = new AetherWorldManager();
             var service = new ManagedBlockService(stubPlugin(), stubDispatch(new ArrayList<>()),
                     worlds, null, null, ManagedBlockServiceTest::stubBlockData)) {
            var guard = service.protectContainer("test", world, 15, 64, 1);
            assertTrue(service.isManagedContainer(id, 15, 64, 1));
            assertFalse(service.isManagedContainer(id, 15, 65, 1));
            var block = stubBlock(world, 15, 64, 1, Material.CHEST,
                    new AtomicReference<>(stubBlockData("minecraft:chest")), true);
            var player = stubPlayer(UUID.randomUUID(), world);
            assertFalse(service.canPlayerBreak(player, block));
            worlds.onChunkUnload(id, 0);
            worlds.onChunkLoad(id, 0);
            assertTrue(service.isManagedContainer(id, 15, 64, 1));
            guard.close();
            assertFalse(service.isManagedContainer(id, 15, 64, 1));
            assertTrue(service.canPlayerBreak(player, block));
            var active = service.protectContainer("test", world, 15, 64, 1);
            worlds.unloadWorld(id);
            assertFalse(service.isManagedContainer(id, 15, 64, 1));
            active.close();
            assertEquals(0, service.managedCount());
        }
    }

    @Test
    void exclusiveContainersShareNoBindingWithBlocksOrStaleHandles() {
        var id = UUID.randomUUID();
        var world = stubWorld(id, "world", new AtomicReference<>());
        try (var worlds = new AetherWorldManager();
             var service = new ManagedBlockService(stubPlugin(), stubDispatch(new ArrayList<>()),
                     worlds, null, null, ManagedBlockServiceTest::stubBlockData)) {
            var old = service.protectContainer("a", world, 15, 64, 0);
            service.protectContainer("b", world, 15, 65, 0);
            service.protectContainer("a", world, 0, 0, 0);
            service.protect("a", world, 1, 64, 0, null);
            assertTrue(service.isProtected(id, 15, 64, 0));
            assertFalse(service.isManagedContainer(id, 1, 64, 0));
            assertThrows(IllegalStateException.class, () -> service.protect("b", world, 15, 64, 0, null));
            assertThrows(IllegalStateException.class, () -> service.protectContainer("b", world, 1, 64, 0));
            assertThrows(IllegalStateException.class, () -> service.protectContainer("b", world, 15, 64, 0));
            assertEquals(3, service.unprotectByOwner("a"));
            assertFalse(service.isManagedContainer(id, 0, 0, 0));
            assertFalse(service.isProtected(id, 15, 64, 0));
            var fresh = service.protectContainer("b", world, 15, 64, 0);
            old.close();
            assertTrue(service.isManagedContainer(id, 15, 64, 0));
            fresh.close();
            assertFalse(service.isManagedContainer(id, 15, 64, 0));
            assertTrue(service.isManagedContainer(id, 15, 65, 0));
            assertEquals(1, service.unprotectByOwner("b"));
            assertEquals(0, service.managedCount());
            assertNull(worlds.findChunkAtBlock(id, 15, 0));
        }
    }

    @Test
    void managedBlockServiceUsesAetherChunkRetiresEmptyAndWritesWal(@TempDir Path tempDir) {
        UUID worldId = UUID.randomUUID();
        AtomicReference<BlockData> stateHolder = new AtomicReference<>(stubBlockData("minecraft:stone"));
        AtomicReference<Block> stoneRef = new AtomicReference<>();
        World world = stubWorld(worldId, "world", stoneRef);
        Player player = stubPlayer(UUID.randomUUID(), world);
        Path journalFile = tempDir.resolve("temp-blocks.bin");
        Plugin plugin = stubPlugin();

        Block stoneBlock = stubBlock(world, 10, 64, 20, Material.STONE, stateHolder, false);
        stoneRef.set(stoneBlock);
        Block bedrockBlock = stubBlock(world, 11, 64, 20, Material.BEDROCK, new AtomicReference<>(stubBlockData("minecraft:bedrock")), false);
        Block chestBlock = stubBlock(world, 12, 64, 20, Material.CHEST, new AtomicReference<>(stubBlockData("minecraft:chest")), true);

        List<Runnable> scheduledExpiries = new ArrayList<>();
        ChunkDispatch stubDispatch = stubDispatch(scheduledExpiries);

        try (AetherWorldManager worlds = new AetherWorldManager();
             ManagedBlockService service = new ManagedBlockService(
                     plugin, stubDispatch, worlds, null, journalFile, ManagedBlockServiceTest::stubBlockData
             )) {
            var reg = service.protect("chests", world, 10, 64, 20, (p, b) -> false);
            assertTrue(service.isProtected(worldId, 10, 64, 20));
            assertNotNull(worlds.findChunkAtBlock(worldId, 10, 20));

            // Protection survives chunk unload because bucket key is persistent
            worlds.onChunkUnload(worldId, PackedPos.packChunk(10 >> 4, 20 >> 4));
            assertTrue(service.isProtected(worldId, 10, 64, 20));

            ManagedBlockListener listener = new ManagedBlockListener(service);
            BlockBreakEvent breakEv = new BlockBreakEvent(stoneBlock, player);
            listener.onBlockBreak(breakEv);
            assertTrue(breakEv.isCancelled());

            List<Block> exploded = new ArrayList<>(List.of(stoneBlock, bedrockBlock));
            listener.onBlockExplode(new BlockExplodeEvent(stoneBlock, stoneBlock.getState(), exploded, 0.0F, ExplosionResult.DESTROY));
            assertEquals(1, exploded.size());
            assertEquals(bedrockBlock, exploded.getFirst());

            reg.close();
            assertEquals(0, service.managedCount());
            assertNull(worlds.findChunkAtBlock(worldId, 10, 20));

            assertNull(service.placeTemporary(List.of(bedrockBlock), stubBlockData("minecraft:ice"), Duration.ZERO));
            assertNull(service.placeTemporary(List.of(chestBlock), stubBlockData("minecraft:ice"), Duration.ZERO));

            assertNotNull(service.placeTemporary(List.of(stoneBlock), stubBlockData("minecraft:ice"), Duration.ofMillis(1000)));
            assertEquals("minecraft:ice", stateHolder.get().getAsString());
            assertEquals(1, scheduledExpiries.size());

            var stale = scheduledExpiries.getFirst();
            assertNotNull(service.placeTemporary(List.of(stoneBlock), stubBlockData("minecraft:packed_ice"), Duration.ofMillis(2000)));
            assertEquals("minecraft:packed_ice", stateHolder.get().getAsString());
            assertEquals(1, scheduledExpiries.size());

            List<TempBlockJournal.SavedBlock> saved = TempBlockJournal.read(journalFile);
            assertEquals(1, saved.size());
            assertEquals("minecraft:stone", saved.getFirst().blockData());

            stoneRef.set((Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                    (proxy, method, args) -> { throw new IllegalStateException("write failed"); }));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> service.restoreTemporary(world, 10, 64, 20));
            assertEquals(1, service.temporaryCount());
            assertEquals(saved, TempBlockJournal.read(journalFile));
            stoneRef.set(stoneBlock);
            stale.run();
            assertEquals("minecraft:packed_ice", stateHolder.get().getAsString());
            scheduledExpiries.removeFirst().run();
            assertEquals("minecraft:stone", stateHolder.get().getAsString());
            assertEquals(0, service.temporaryCount());
        }
    }

    @Test
    void multiWorldWalRecoveryPreservesPendingWorldsAcrossPartialRestarts(@TempDir Path tempDir) {
        UUID worldId = UUID.randomUUID();
        UUID otherWorldId = UUID.randomUUID();
        AtomicReference<BlockData> stateHolder = new AtomicReference<>(stubBlockData("minecraft:ice"));
        AtomicReference<BlockData> otherState = new AtomicReference<>(stubBlockData("minecraft:glass"));
        AtomicReference<Block> stoneRef = new AtomicReference<>();
        AtomicReference<Block> otherRef = new AtomicReference<>();
        World world = stubWorld(worldId, "world", stoneRef);
        World otherWorld = stubWorld(otherWorldId, "world_nether", otherRef);
        Block stoneBlock = stubBlock(world, 10, 64, 20, Material.STONE, stateHolder, false);
        stoneRef.set(stoneBlock);
        otherRef.set(stubBlock(otherWorld, 5, 60, 5, Material.NETHERRACK, otherState, false));
        Path journalFile = tempDir.resolve("temp-blocks.bin");
        Plugin plugin = stubPlugin();
        ChunkDispatch stubDispatch = stubDispatch(new ArrayList<>());

        TempBlockJournal.write(journalFile, List.of(
                new TempBlockJournal.SavedBlock(worldId, PackedPos.packBlock(10, 64, 20), "minecraft:stone"),
                new TempBlockJournal.SavedBlock(otherWorldId, PackedPos.packBlock(5, 60, 5), "minecraft:netherrack")
        ));

        try (AetherWorldManager worlds = new AetherWorldManager();
             ManagedBlockService partial = new ManagedBlockService(
                     plugin, stubDispatch, worlds, null, journalFile, ManagedBlockServiceTest::stubBlockData
             )) {
            assertEquals(0, partial.recoverFromDisk());
            assertEquals(2, partial.pendingRecoveryCount());
            assertTrue(Files.exists(journalFile));

            ManagedBlockListener listener = new ManagedBlockListener(partial);
            listener.onWorldLoad(new WorldLoadEvent(world));
            assertEquals(1, partial.pendingRecoveryCount());
            assertEquals("minecraft:stone", stateHolder.get().getAsString());

            partial.placeTemporary(List.of(stoneBlock), stubBlockData("minecraft:ice"), Duration.ZERO);
            assertEquals(2, TempBlockJournal.read(journalFile).size());
        }

        List<TempBlockJournal.SavedBlock> afterClose = TempBlockJournal.read(journalFile);
        assertTrue(afterClose.stream().anyMatch(b -> b.worldId().equals(otherWorldId)));

        try (AetherWorldManager worlds = new AetherWorldManager();
             ManagedBlockService finalRecovery = new ManagedBlockService(
                     plugin, stubDispatch, worlds, null, journalFile, ManagedBlockServiceTest::stubBlockData
             )) {
            finalRecovery.recoverFromDisk();
            ManagedBlockListener listener = new ManagedBlockListener(finalRecovery);
            listener.onWorldLoad(new WorldLoadEvent(otherWorld));
            assertEquals("minecraft:netherrack", otherState.get().getAsString());
            assertEquals(1, finalRecovery.pendingRecoveryCount());
            listener.onWorldLoad(new WorldLoadEvent(world));
            assertEquals(0, finalRecovery.pendingRecoveryCount());
            assertFalse(Files.exists(journalFile));
        }
    }

    @Test
    void dispatchedRecoveryRemainsDurableUntilActualRestore(@TempDir Path root) {
        var id = UUID.randomUUID();
        var world = stubWorld(id, "delay", new AtomicReference<>());
        var file = root.resolve("temp.bin");
        var entry = new TempBlockJournal.SavedBlock(id, 1L, "minecraft:stone");
        TempBlockJournal.write(file, List.of(entry));
        var journal = new TempBlockJournal(null, file, List::of);
        journal.recoverFromDisk((w, e) -> {}, () -> {});
        assertEquals(1, journal.recoverWorld(world, (w, e) -> {}));
        assertEquals(0, journal.recoverWorld(world, (w, e) -> {}));
        journal.closeAndFlush();
        assertEquals(List.of(entry), TempBlockJournal.read(file));
        var retry = new TempBlockJournal(null, file, List::of);
        retry.recoverFromDisk((w, e) -> {}, () -> {});
        assertEquals(1, retry.recoverWorld(world, (w, e) -> retry.restored(e)));
        assertFalse(Files.exists(file));
    }

    @Test
    void bucketCachesBreakProbeAndPreservesReplacementRegistration() {
        ManagedBlockBucket bucket = new ManagedBlockBucket();
        long pos1 = PackedPos.packBlock(1, 64, 1);
        long pos2 = PackedPos.packBlock(2, 64, 1);
        assertSame(ManagedBlockBucket.BreakProbe.ALLOWED, bucket.probeBreak(pos1));

        ManagedBlockBucket.ManagedEntry noGuard = new ManagedBlockBucket.ManagedEntry("o1", null, false);
        assertEquals(1, bucket.putManaged(pos1, noGuard));
        assertSame(ManagedBlockBucket.BreakProbe.MANAGED_DENY, bucket.probeBreak(pos1));

        ManagedBlockBucket.ManagedEntry withGuard = new ManagedBlockBucket.ManagedEntry("o1", (p, b) -> true, false);
        assertEquals(1, bucket.putManaged(pos2, withGuard));
        ManagedBlockBucket.BreakProbe probeA = bucket.probeBreak(pos2);
        ManagedBlockBucket.BreakProbe probeB = bucket.probeBreak(pos2);
        assertSame(probeA, probeB);

        ManagedBlockBucket.ManagedEntry replacement = new ManagedBlockBucket.ManagedEntry("o2", null, false);
        assertEquals(0, bucket.putManaged(pos1, replacement));
        assertFalse(bucket.removeManaged(pos1, noGuard));
        assertTrue(bucket.contains(pos1));
        assertTrue(bucket.removeManaged(pos1, replacement));
        assertFalse(bucket.contains(pos1));
    }

    @Test
    void concurrentManagedBlockAccessResizesAndRetiresCleanly() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId, "world", new AtomicReference<>());
        Player player = stubPlayer(UUID.randomUUID(), world);
        Block probeBlock = stubBlock(world, 3, 64, 3, Material.STONE,
                new AtomicReference<>(stubBlockData("minecraft:stone")), false);
        AtomicBoolean writersDone = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(6);

        try (AetherWorldManager worlds = new AetherWorldManager();
             ManagedBlockService service = new ManagedBlockService(
                     stubPlugin(), stubDispatch(new ArrayList<>()), worlds, null, null,
                     ManagedBlockServiceTest::stubBlockData
             );
             ExecutorService pool = Executors.newFixedThreadPool(6)) {
            for (int r = 0; r < 4; r++) {
                pool.submit(() -> runManagedReader(service, worldId, player, probeBlock, writersDone, failure, done));
            }
            for (int w = 0; w < 2; w++) {
                int writer = w;
                pool.submit(() -> runManagedWriter(service, world, writer, failure, done));
            }
            pool.submit(() -> {
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    writersDone.set(true);
                }
            });
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertEquals(0, service.managedCount());
            assertNull(worlds.findChunkAtBlock(worldId, 0, 0));
        }
    }

    private static void runManagedReader(
            ManagedBlockService service, UUID worldId, Player player, Block probeBlock,
            AtomicBoolean writersDone, AtomicReference<Throwable> failure, CountDownLatch done
    ) {
        try {
            int round = 0;
            while (!writersDone.get() || round < 20) {
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        service.isProtected(worldId, x, 64, z);
                        service.isManagedContainer(worldId, x, 65, z);
                    }
                }
                service.canPlayerBreak(player, probeBlock);
                round++;
            }
        } catch (Throwable ex) {
            failure.compareAndSet(null, ex);
        } finally {
            done.countDown();
        }
    }

    private static void runManagedWriter(
            ManagedBlockService service, World world, int writer,
            AtomicReference<Throwable> failure, CountDownLatch done
    ) {
        try {
            String owner = "owner-" + writer;
            List<ResourceScope.Registration> regs = new ArrayList<>(128);
            int y = 64 + writer;
            for (int i = 0; i < 128; i++) {
                int x = i & 15;
                int z = (i >> 4) & 15;
                regs.add(writer == 0 ? service.protect(owner, world, x, y, z, (p, b) -> false)
                        : service.protectContainer(owner, world, x, y, z));
            }
            for (int i = 0; i < 64; i++) {
                regs.get(i).close();
            }
            service.unprotectByOwner(owner);
        } catch (Throwable ex) {
            failure.compareAndSet(null, ex);
        } finally {
            done.countDown();
        }
    }

    private static ChunkDispatch stubDispatch(List<Runnable> scheduledExpiries) {
        return new ChunkDispatch() {
            @Override public boolean stopping() { return false; }
            @Override public void runAtBlock(World w, int bx, int bz, Runnable task) { task.run(); }
            @Override public ResourceScope.Registration expireAtChunk(World w, int cx, int cz, long millis, Runnable task) {
                scheduledExpiries.add(task);
                return () -> scheduledExpiries.remove(task);
            }
        };
    }

    private static World stubWorld(UUID worldId, String name, AtomicReference<Block> blockRef) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> worldId;
                    case "getName" -> name;
                    case "getBlockAt" -> blockRef.get();
                    case "isChunkLoaded" -> false;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> worldId.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Player stubPlayer(UUID uid, World world) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "getWorld" -> world;
                    case "getLocation" -> new Location(world, 1, 64, 1);
                    case "getGameMode" -> GameMode.SURVIVAL;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Block stubBlock(
            World world, int x, int y, int z, Material type, AtomicReference<BlockData> data, boolean tileState
    ) {
        Class<?>[] stateIfaces = tileState ? new Class<?>[]{TileState.class} : new Class<?>[]{BlockState.class};
        BlockState state = (BlockState) Proxy.newProxyInstance(BlockState.class.getClassLoader(), stateIfaces,
                (p, m, a) -> "equals".equals(m.getName()) ? p == a[0] : null);
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWorld" -> world;
                    case "getX" -> x;
                    case "getY" -> y;
                    case "getZ" -> z;
                    case "getType" -> type;
                    case "getState" -> state;
                    case "getBlockData" -> data.get();
                    case "setBlockData" -> { data.set((BlockData) args[0]); yield null; }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static BlockData stubBlockData(String asString) {
        return (BlockData) Proxy.newProxyInstance(BlockData.class.getClassLoader(), new Class<?>[]{BlockData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAsString" -> asString;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> asString.hashCode();
                    case "toString" -> asString;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Plugin stubPlugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> "getName".equals(m.getName()) ? "AetherTest" : null);
    }

    @Test
    void batchUsesOneTimerAndReplacingTheCenterKeepsTheRemainingExpiry() {
        UUID id = UUID.randomUUID();
        var blocks = new java.util.HashMap<Integer, Block>();
        World world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getUID" -> id;
                    case "getBlockAt" -> blocks.get((Integer) args[0]);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var first = new AtomicReference<>(stubBlockData("minecraft:stone"));
        var second = new AtomicReference<>(stubBlockData("minecraft:dirt"));
        var center = stubBlock(world, 1, 64, 0, Material.STONE, first, false);
        var side = stubBlock(world, 2, 64, 0, Material.DIRT, second, false);
        blocks.put(1, center);
        blocks.put(2, side);
        var timers = new ArrayList<Runnable>();
        var ice = stubBlockData("minecraft:ice");
        try (var worlds = new AetherWorldManager();
             var service = new ManagedBlockService(stubPlugin(), stubDispatch(timers), worlds, null, null,
                     ManagedBlockServiceTest::stubBlockData)) {
            var outside = stubBlock(world, 16, 64, 0, Material.DIRT, second, false);
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> service.placeTemporary(List.of(center, outside), ice, Duration.ofMillis(500)));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> service.placeTemporary(List.of(center, center), ice, Duration.ofMillis(500)));
            var denied = stubBlock(world, 1, 64, 0, Material.BEDROCK, first, false);
            assertNull(service.placeTemporary(List.of(denied, side), ice, Duration.ofMillis(500)));
            assertEquals("minecraft:dirt", second.get().getAsString());
            var original = service.placeTemporary(List.of(center, side), ice, Duration.ofMillis(500));
            assertNotNull(original);
            assertFalse(original.ended().toCompletableFuture().isDone());
            assertEquals(1, timers.size());
            assertEquals(2, service.temporaryCount());
            var replacement = service.placeTemporary(List.of(center), stubBlockData("minecraft:glass"), Duration.ofMillis(1000));
            assertTrue(original.ended().toCompletableFuture().isDone());
            assertFalse(replacement.ended().toCompletableFuture().isDone());
            assertEquals(2, timers.size());
            Runnable oldTimer = timers.getFirst();
            original.release();
            original.release();
            assertEquals(1, timers.size());
            oldTimer.run();
            assertEquals("minecraft:dirt", second.get().getAsString());
            assertEquals("minecraft:glass", first.get().getAsString());
            assertFalse(replacement.ended().toCompletableFuture().isDone());
            timers.removeFirst().run();
            assertTrue(replacement.ended().toCompletableFuture().isDone());
            assertEquals("minecraft:stone", first.get().getAsString());
            assertEquals(0, service.temporaryCount());
        }
        try (var worlds = new AetherWorldManager();
             var service = new ManagedBlockService(stubPlugin(), stubDispatch(List.of()), worlds, null, null,
                     ManagedBlockServiceTest::stubBlockData)) {
            org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                    () -> service.placeTemporary(List.of(center, side), ice, Duration.ofMillis(250)));
            assertEquals("minecraft:stone", first.get().getAsString());
            assertEquals("minecraft:dirt", second.get().getAsString());
            assertEquals(0, service.temporaryCount());
        }
    }
}

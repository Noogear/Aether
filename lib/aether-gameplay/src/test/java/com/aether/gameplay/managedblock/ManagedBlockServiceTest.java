package com.aether.gameplay.managedblock;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ManagedBlockService}, {@link ManagedBlockListener}, {@link AetherChunk} attachment
 * lifecycle, and {@link TempBlockWal} crash recovery.
 */
final class ManagedBlockServiceTest {

    @Test
    void managedBlockServiceUsesAetherChunkRetiresEmptyAndWritesWal(@TempDir Path tempDir) {
        UUID worldId = UUID.randomUUID();
        AtomicReference<BlockData> stateHolder = new AtomicReference<>(stubBlockData("minecraft:stone"));
        AtomicReference<Block> stoneRef = new AtomicReference<>();
        World world = stubWorld(worldId, "world", stoneRef);
        Player player = stubPlayer(UUID.randomUUID(), world);
        Path walFile = tempDir.resolve("temp-blocks.wal");
        Plugin plugin = stubPlugin();

        Block stoneBlock = stubBlock(world, 10, 64, 20, Material.STONE, stateHolder, false);
        stoneRef.set(stoneBlock);
        Block bedrockBlock = stubBlock(world, 11, 64, 20, Material.BEDROCK, new AtomicReference<>(stubBlockData("minecraft:bedrock")), false);
        Block chestBlock = stubBlock(world, 12, 64, 20, Material.CHEST, new AtomicReference<>(stubBlockData("minecraft:chest")), true);

        List<Runnable> scheduledExpiries = new ArrayList<>();
        ManagedBlockService.ChunkDispatch stubDispatch = stubDispatch(scheduledExpiries);

        try (AetherWorldManager worlds = AetherWorldManager.forStandalone();
             ManagedBlockService service = new ManagedBlockService(
                     plugin, stubDispatch, worlds, null, walFile, ManagedBlockServiceTest::stubBlockData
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

            assertEquals(0L, service.placeTemporary(bedrockBlock, stubBlockData("minecraft:ice"), 0L));
            assertEquals(0L, service.placeTemporary(chestBlock, stubBlockData("minecraft:ice"), 0L));

            long tok1 = service.placeTemporary(stoneBlock, stubBlockData("minecraft:ice"), 20L);
            assertNotEquals(0L, tok1);
            assertEquals("minecraft:ice", stateHolder.get().getAsString());
            assertEquals(1, scheduledExpiries.size());

            long tok2 = service.placeTemporary(stoneBlock, stubBlockData("minecraft:packed_ice"), 40L);
            assertTrue(tok2 > tok1);
            assertEquals("minecraft:packed_ice", stateHolder.get().getAsString());
            assertEquals(1, scheduledExpiries.size());

            List<TempBlockWal.SavedBlock> saved = TempBlockWal.replay(walFile);
            assertEquals(1, saved.size());
            assertEquals("minecraft:stone", saved.getFirst().blockData());

            assertFalse(service.restoreByTokenForTest(world, 10, 64, 20, tok1));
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
        Path walFile = tempDir.resolve("temp-blocks.wal");
        Plugin plugin = stubPlugin();
        ManagedBlockService.ChunkDispatch stubDispatch = stubDispatch(new ArrayList<>());

        try (TempBlockWal seed = new TempBlockWal(walFile)) {
            seed.compact(List.of(
                    new TempBlockWal.SavedBlock(worldId, PackedPos.packBlock(10, 64, 20), "minecraft:stone"),
                    new TempBlockWal.SavedBlock(otherWorldId, PackedPos.packBlock(5, 60, 5), "minecraft:netherrack")
            ));
        }

        try (AetherWorldManager worlds = AetherWorldManager.forStandalone();
             ManagedBlockService partial = new ManagedBlockService(
                     plugin, stubDispatch, worlds, null, walFile, ManagedBlockServiceTest::stubBlockData
             )) {
            assertEquals(0, partial.recoverFromDisk());
            assertEquals(2, partial.pendingRecoveryCount());
            assertTrue(Files.exists(walFile));

            ManagedBlockListener listener = new ManagedBlockListener(partial);
            listener.onWorldLoad(new WorldLoadEvent(world));
            assertEquals(1, partial.pendingRecoveryCount());
            assertEquals("minecraft:stone", stateHolder.get().getAsString());

            partial.placeTemporary(stoneBlock, stubBlockData("minecraft:ice"), 0L);
            assertEquals(2, TempBlockWal.replay(walFile).size());
        }

        List<TempBlockWal.SavedBlock> afterClose = TempBlockWal.replay(walFile);
        assertTrue(afterClose.stream().anyMatch(b -> b.worldId().equals(otherWorldId)));

        try (AetherWorldManager worlds = AetherWorldManager.forStandalone();
             ManagedBlockService finalRecovery = new ManagedBlockService(
                     plugin, stubDispatch, worlds, null, walFile, ManagedBlockServiceTest::stubBlockData
             )) {
            finalRecovery.recoverFromDisk();
            ManagedBlockListener listener = new ManagedBlockListener(finalRecovery);
            listener.onWorldLoad(new WorldLoadEvent(otherWorld));
            assertEquals("minecraft:netherrack", otherState.get().getAsString());
            assertEquals(1, finalRecovery.pendingRecoveryCount());
            listener.onWorldLoad(new WorldLoadEvent(world));
            assertEquals(0, finalRecovery.pendingRecoveryCount());
            assertFalse(Files.exists(walFile));
        }
    }

    private static ManagedBlockService.ChunkDispatch stubDispatch(List<Runnable> scheduledExpiries) {
        return new ManagedBlockService.ChunkDispatch() {
            @Override public void runAtBlock(World w, int bx, int bz, Runnable task) { task.run(); }
            @Override public ResourceScope.Registration runAtChunkDelayed(World w, int cx, int cz, long d, Runnable task) {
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
}

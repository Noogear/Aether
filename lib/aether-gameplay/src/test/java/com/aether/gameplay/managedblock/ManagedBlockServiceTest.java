package com.aether.gameplay.managedblock;

import com.aether.core.kernel.ResourceScope;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ManagedBlockService}, {@link ManagedBlockListener}, and {@link TempBlockJournal}.
 */
final class ManagedBlockServiceTest {

    @Test
    void managedBlockServiceProtectsBlocksHandlesTempOverlapAndWritesRecoveryJournal(@TempDir Path tempDir) {
        UUID worldId = UUID.randomUUID();
        AtomicReference<BlockData> stateHolder = new AtomicReference<>(stubBlockData("minecraft:stone"));
        AtomicReference<Block> stoneRef = new AtomicReference<>();
        World world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> worldId;
                    case "getName" -> "world";
                    case "getBlockAt" -> stoneRef.get();
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> worldId.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        Player player = stubPlayer(UUID.randomUUID(), world);
        Path journal = tempDir.resolve("temp-blocks.bin");
        Plugin plugin = stubPlugin();

        Block stoneBlock = stubBlock(world, 10, 64, 20, Material.STONE, stateHolder, false);
        stoneRef.set(stoneBlock);
        Block bedrockBlock = stubBlock(world, 11, 64, 20, Material.BEDROCK, new AtomicReference<>(stubBlockData("minecraft:bedrock")), false);
        Block chestBlock = stubBlock(world, 12, 64, 20, Material.CHEST, new AtomicReference<>(stubBlockData("minecraft:chest")), true);

        List<Runnable> scheduledExpiries = new ArrayList<>();
        ManagedBlockService.ChunkDispatch stubDispatch = new ManagedBlockService.ChunkDispatch() {
            @Override public void runAtBlock(World w, int bx, int bz, Runnable task) { task.run(); }
            @Override public ResourceScope.Registration runAtChunkDelayed(World w, int cx, int cz, long d, Runnable task) {
                scheduledExpiries.add(task);
                return () -> scheduledExpiries.remove(task);
            }
        };

        try (ManagedBlockService service = new ManagedBlockService(
                plugin, stubDispatch, null, journal, ManagedBlockServiceTest::stubBlockData
        )) {
            var reg = service.protect("chests", world, 10, 64, 20, (p, b) -> false);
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

            List<TempBlockJournal.SavedBlock> saved = TempBlockJournal.read(journal);
            assertEquals(1, saved.size());
            assertEquals("minecraft:stone", saved.getFirst().blockData());

            assertFalse(service.restoreByTokenForTest(world, 10, 64, 20, tok1));
            assertEquals("minecraft:packed_ice", stateHolder.get().getAsString());
            scheduledExpiries.removeFirst().run();
            assertEquals("minecraft:stone", stateHolder.get().getAsString());
            assertEquals(0, service.temporaryCount());
        }

        stateHolder.set(stubBlockData("minecraft:ice"));
        TempBlockJournal.write(journal, List.of(
                new TempBlockJournal.SavedBlock(worldId, 10, 64, 20, "minecraft:stone")
        ));
        try (ManagedBlockService recovered = new ManagedBlockService(
                plugin, stubDispatch, null, journal, ManagedBlockServiceTest::stubBlockData
        )) {
            assertEquals(0, recovered.recoverFromDisk());
            assertEquals(1, recovered.pendingRecoveryCount());
            assertTrue(Files.exists(journal));
            assertEquals("minecraft:ice", stateHolder.get().getAsString());

            assertEquals(1, recovered.recoverWorld(world));
            assertEquals(0, recovered.pendingRecoveryCount());
            assertEquals("minecraft:stone", stateHolder.get().getAsString());
            assertFalse(Files.exists(journal));
        }

        // Multi-world partial recovery: placing new temp block and closing must preserve unrecovered worlds on disk
        UUID otherWorldId = UUID.randomUUID();
        AtomicReference<BlockData> otherState = new AtomicReference<>(stubBlockData("minecraft:glass"));
        AtomicReference<Block> otherRef = new AtomicReference<>();
        World otherWorld = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> otherWorldId;
                    case "getName" -> "world_nether";
                    case "getBlockAt" -> otherRef.get();
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> otherWorldId.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        otherRef.set(stubBlock(otherWorld, 5, 60, 5, Material.NETHERRACK, otherState, false));
        stateHolder.set(stubBlockData("minecraft:ice"));
        TempBlockJournal.write(journal, List.of(
                new TempBlockJournal.SavedBlock(worldId, 10, 64, 20, "minecraft:stone"),
                new TempBlockJournal.SavedBlock(otherWorldId, 5, 60, 5, "minecraft:netherrack")
        ));
        try (ManagedBlockService partial = new ManagedBlockService(
                plugin, stubDispatch, null, journal, ManagedBlockServiceTest::stubBlockData
        )) {
            assertEquals(0, partial.recoverFromDisk());
            assertEquals(2, partial.pendingRecoveryCount());
            ManagedBlockListener listener = new ManagedBlockListener(partial);
            listener.onWorldLoad(new WorldLoadEvent(world));
            assertEquals(1, partial.pendingRecoveryCount());
            assertEquals("minecraft:stone", stateHolder.get().getAsString());
            // Placing a new temp block while otherWorldId is still pending must keep both in journal
            partial.placeTemporary(stoneBlock, stubBlockData("minecraft:ice"), 0L);
            assertEquals(2, TempBlockJournal.read(journal).size());
        }
        // Closing kept unrecovered world + unloaded temp block safely persisted on disk
        List<TempBlockJournal.SavedBlock> afterClose = TempBlockJournal.read(journal);
        assertTrue(afterClose.stream().anyMatch(b -> b.worldId().equals(otherWorldId)));
        try (ManagedBlockService finalRecovery = new ManagedBlockService(
                plugin, stubDispatch, null, journal, ManagedBlockServiceTest::stubBlockData
        )) {
            finalRecovery.recoverFromDisk();
            new ManagedBlockListener(finalRecovery).onWorldLoad(new WorldLoadEvent(otherWorld));
            assertEquals("minecraft:netherrack", otherState.get().getAsString());
        }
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

package com.aether.engine.world;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Stage C3 {@code aether-engine.world}: Mojang {@link SectionPos} packing parity,
 * BlockEntity NBT support, native Paper 26.3 {@code LZ4} {@link ChunkTemplate} serialization &amp;
 * {@link StructureRotation} block-state rotation, and non-blocking {@link AsyncChunkLease} serialization.
 */
final class WorldEngineTest {
    @Test
    void sparseTemplatesCannotOverwriteAirEvenWhenThePasteRequestsIt() {
        var source = ChunkTemplate.builder(3, 1, 1, 1, 0, 0)
                .set(1, 0, 0, "minecraft:stone").set(2, 0, 0, "minecraft:structure_void").build();
        var sparse = source.withContent(new TemplateContent(false, null, List.of()));
        var seen = new ArrayList<StructureRotation>();
        for (var turn : StructureRotation.values()) {
            var full = source.toEditBatch(0, 64, 0, turn, false, s -> stubBlockData(s, seen));
            var ignored = source.toEditBatch(0, 64, 0, turn, true, s -> stubBlockData(s, seen));
            var skipped = sparse.toEditBatch(0, 64, 0, turn, false, s -> stubBlockData(s, seen));
            assertEquals(2, full.blockCount());
            assertEquals(1, ignored.blockCount());
            assertEquals(1, skipped.blockCount());
        }
    }

    @Test
    void sparseKeysArePackedAndCannotMutateAnEditResult() {
        long[] keys = WorldEditEngine.rectangle(0, 3, -1, 2);
        assertArrayEquals(new long[]{PackedPos.packChunk(-1, 2), PackedPos.packChunk(0, 2),
                PackedPos.packChunk(-1, 3), PackedPos.packChunk(0, 3)}, keys);
        var result = new WorldEditEngine.EditResult(4, 0, 0, 0, keys);
        keys[0] = 0;
        result.affectedChunkKeys()[0] = 0;
        assertEquals(PackedPos.packChunk(-1, 2), result.affectedChunkKeys()[0]);
        assertThrows(IllegalArgumentException.class, () -> WorldEditEngine.rectangle(Integer.MIN_VALUE, 0, 100, 0));
    }

    @Test
    void sectionLocalPackingMatchesMojangSectionPosBitForBit() {
        int[][] samples = {
                {0, 0, 0},
                {15, 15, 15},
                {-1, -64, -1},
                {-17, 319, 42},
                {12345, -33, -9876}
        };
        for (int[] s : samples) {
            short ours = BlockEditBatch.packSectionLocal(s[0], s[1], s[2]);
            short mojang = SectionPos.sectionRelativePos(new BlockPos(s[0], s[1], s[2]));
            assertEquals(mojang, ours);
            assertEquals(SectionPos.sectionRelativeX(mojang), BlockEditBatch.unpackLocalX(ours));
            assertEquals(SectionPos.sectionRelativeY(mojang), BlockEditBatch.unpackLocalY(ours));
            assertEquals(SectionPos.sectionRelativeZ(mojang), BlockEditBatch.unpackLocalZ(ours));
        }
    }

    @Test
    void blockEditBatchPartitionsMultiChunkBoxAndTracksBlockEntityNbt() {
        BlockData stone = stubBlockData("minecraft:stone", new ArrayList<>());
        BlockData chest = stubBlockData("minecraft:chest[facing=north]", new ArrayList<>());
        byte[] chestNbt = "mock-nbt".getBytes(StandardCharsets.UTF_8);

        BlockEditBatch.Builder builder = BlockEditBatch.builder()
                .fillBox(14, 63, 14, 17, 65, 17, stone)
                .set(15, 64, 15, chest, chestNbt);
        BlockEditBatch batch = builder.build();

        // Subsequent builder and byte[] mutations must not corrupt the immutable batch snapshot
        builder.set(32, 64, 32, stone);
        builder.set(15, 64, 15, stone);
        chestNbt[0] = 'X';
        assertEquals(4 * 3 * 4, batch.blockCount());
        assertEquals(batch.chunkCount(), batch.chunkKeys().length);
        assertEquals(1, batch.blockEntityCount());
        assertEquals(4, batch.chunkCount());
        assertFalse(batch.rawChunks().containsKey(PackedPos.packChunk(2, 2)));
        BlockEditBatch.ChunkEdits c00 = batch.rawChunks().get(PackedPos.packChunk(0, 0));
        assertNotNull(c00);
        short local = BlockEditBatch.packSectionLocal(15, 64, 15);
        assertEquals("minecraft:chest[facing=north]", c00.sections.get(64 >> 4).get(local).getAsString());
        var beSection = c00.blockEntitiesForSection(64 >> 4);
        assertNotNull(beSection);
        assertArrayEquals("mock-nbt".getBytes(StandardCharsets.UTF_8), beSection.get(local));
        assertFalse(batch.isEmpty());
    }

    @Test
    void chunkTemplateLz4RoundTripRotationBlockEntityNbtAndBatchCompilationWork(@TempDir Path tempDir) throws IOException {
        byte[] starterChestNbt = "chest-ice-lava".getBytes(StandardCharsets.UTF_8);
        ChunkTemplate original = ChunkTemplate.builder(4, 3, 2, 1, 0, 0)
                .set(0, 0, 0, "minecraft:chest[facing=north]")
                .setBlockEntityNbt(0, 0, 0, starterChestNbt)
                .set(3, 1, 1, "minecraft:oak_log[axis=x]")
                .set(1, 2, 0, "minecraft:diamond_block")
                .build();

        assertEquals(24, original.volume());
        assertEquals(4, original.paletteSize());
        assertEquals(1, original.blockEntityCount());
        assertArrayEquals(starterChestNbt, original.blockEntityNbtAt(0, 0, 0));

        // LZ4 v2 binary serialization & disk round-trip preserves BlockEntity NBT
        byte[] compressed = original.toLz4Bytes();
        ChunkTemplate restored = ChunkTemplate.fromLz4Bytes(compressed);
        assertEquals(original.sizeX(), restored.sizeX());
        assertEquals(original.sizeZ(), restored.sizeZ());
        assertEquals(1, restored.blockEntityCount());
        assertArrayEquals(starterChestNbt, restored.blockEntityNbtAt(0, 0, 0));
        assertEquals("minecraft:oak_log[axis=x]", restored.stateAt(3, 1, 1));

        Path file = tempDir.resolve("island.aeth");
        original.saveToFile(file);
        ChunkTemplate fromDisk = ChunkTemplate.loadFromFile(file);
        assertArrayEquals(starterChestNbt, fromDisk.blockEntityNbtAt(0, 0, 0));

        assertThrows(IOException.class, () -> ChunkTemplate.fromLz4Bytes(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}));

        // Rotation rotates coordinates, BlockEntity indices, AND delegates BlockData#rotate
        ChunkTemplate rot1 = original.rotate(StructureRotation.CLOCKWISE_90, (s, r) -> s + "@" + r.name());
        assertEquals(2, rot1.sizeX());
        assertEquals(4, rot1.sizeZ());
        assertEquals("minecraft:chest[facing=north]@CLOCKWISE_90", rot1.stateAt(1, 0, 0));
        assertArrayEquals(starterChestNbt, rot1.blockEntityNbtAt(1, 0, 0));

        List<StructureRotation> appliedRotations = new ArrayList<>();
        BlockEditBatch sparseRotated = original.toEditBatch(
                100, 64, 100, StructureRotation.CLOCKWISE_90, true,
                stateStr -> stubBlockData(stateStr, appliedRotations)
        );
        assertEquals(3, sparseRotated.blockCount());
        assertEquals(1, sparseRotated.blockEntityCount());
        assertEquals(3, appliedRotations.size());
        assertTrue(appliedRotations.stream().allMatch(r -> r == StructureRotation.CLOCKWISE_90));
    }

    @Test
    void chunkTemplateInlineRotationsPrefixNbtAndSharedAppendBatchWork() {
        byte[] oldNbt = "old".getBytes(StandardCharsets.UTF_8);
        byte[] newNbt = "replaced".getBytes(StandardCharsets.UTF_8);
        ChunkTemplate tpl = ChunkTemplate.builder(3, 2, 2, 0, 0, 0)
                .set(0, 0, 0, "minecraft:chest[facing=north]")
                .setBlockEntityNbt(0, 0, 0, oldNbt)
                .set(2, 1, 1, "minecraft:stone")
                .build();
        for (StructureRotation rot : StructureRotation.values()) {
            List<StructureRotation> seen = new ArrayList<>();
            BlockEditBatch batch = tpl.toEditBatch(10, 64, 20, rot, true, s -> stubBlockData(s, seen));
            assertEquals(2, batch.blockCount());
            assertEquals(1, batch.blockEntityCount());
            assertEquals(rot == StructureRotation.NONE ? 0 : 2, seen.size());
        }
        ChunkTemplate replaced = tpl.withBlockEntityNbtForPrefix("minecraft:chest", newNbt);
        assertArrayEquals(newNbt, replaced.blockEntityNbtAt(0, 0, 0));
        assertArrayEquals(oldNbt, tpl.blockEntityNbtAt(0, 0, 0));
        java.util.Map<String, BlockData> shared = new java.util.HashMap<>();
        BlockEditBatch.Builder merged = BlockEditBatch.builder();
        List<StructureRotation> unused = new ArrayList<>();
        replaced.appendToBatch(merged, 0, 64, 0, true, shared, s -> stubBlockData(s, unused));
        replaced.appendToBatch(merged, 16, 64, 0, true, shared, s -> stubBlockData(s, unused));
        BlockEditBatch built = merged.build();
        assertEquals(4, built.blockCount());
        assertEquals(2, built.chunkCount());
        assertEquals(2, shared.size());
    }

    @Test
    void asyncChunkLeaseSerializesOverlapsRunsDisjointInParallelAndHasZeroLeaks() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        Plugin plugin = stubPlugin();
        assertThrows(IllegalArgumentException.class, () -> new WorldEditEngine.PasteOptions(true, false, true, 0));

        try (ResourceScope scope = new ResourceScope(ex -> { throw new AssertionError(ex); });
             ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
                 throw new AssertionError(ex);
             }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
            PacketTransport transport = new PacketTransport(loops, ingress);
            WorldEditEngine engine = new WorldEditEngine(new AetherScheduler(plugin, scope), transport);

            WorldEditEngine.EditResult empty = engine.applyBatch(
                    world, BlockEditBatch.builder().build(), WorldEditEngine.PasteOptions.FAST
            ).get(2, TimeUnit.SECONDS);
            assertEquals(0, empty.blocksWritten());

            AsyncChunkLease leases = engine.leases();
            long c00 = PackedPos.packChunk(0, 0);
            long c01 = PackedPos.packChunk(0, 1);
            long c99 = PackedPos.packChunk(9, 9);

            // 1. First reservation on (0,0)+(0,1) is ready immediately
            AsyncChunkLease.Reservation r1 = leases.reserve(worldId, new long[]{c01, c00, c00});
            assertTrue(r1.ready().isDone());
            assertEquals(2, leases.inFlightChunks(worldId));

            // 2. Disjoint reservation on (9,9) is ALSO ready immediately in parallel
            AsyncChunkLease.Reservation disjoint = leases.reserve(worldId, new long[]{c99});
            assertTrue(disjoint.ready().isDone());
            disjoint.release().run();

            // 3. Overlapping reservation on (0,1)+(9,9) waits non-blockingly for r1
            AsyncChunkLease.Reservation overlap = leases.reserve(worldId, new long[]{c99, c01});
            assertFalse(overlap.ready().isDone());

            r1.release().run();
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> overlap.ready().get(2, TimeUnit.SECONDS));
            assertTrue(overlap.ready().isDone());
            overlap.release().run();

            // 4. All released -> zero leaked entries in tail map
            assertEquals(0, leases.inFlightChunks(worldId));
        }
    }

    private static BlockData stubBlockData(String asString, List<StructureRotation> rotationsOut) {
        return (BlockData) Proxy.newProxyInstance(
                BlockData.class.getClassLoader(),
                new Class<?>[]{BlockData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAsString" -> asString;
                    case "rotate" -> {
                        rotationsOut.add((StructureRotation) args[0]);
                        yield null;
                    }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> asString.hashCode();
                    case "toString" -> asString;
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static World stubWorld(UUID uid) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> "world_test";
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static Plugin stubPlugin() {
        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "AetherTest";
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    @Test
    void failedInlineMutationWaitsForAcceptedPrefixBeforeRollbackAndRelease() {
        var first = new CompletableFuture<Void>();
        var order = new ArrayList<String>();
        var result = WorldEditEngine.submitWave(5, 8, index -> {
            order.add("submit" + index);
            if (index == 6) throw new IllegalStateException("inline");
            return first;
        }).whenComplete((v, error) -> order.add("rollback")).whenComplete((v, error) -> order.add("release"));
        assertFalse(result.isDone());
        assertEquals(List.of("submit5", "submit6"), order);
        first.complete(null);
        assertEquals("inline", assertThrows(CompletionException.class, result::join).getCause().getMessage());
        assertEquals(List.of("submit5", "submit6", "rollback", "release"), order);
    }


    @Test void clippedBatchesKeepOnlyTheSelectedColumnAndValidateTilePayloadsBeforeMutation() {
        byte[] chest = ChunkTemplateImporters.chest(List.of());
        var source = ChunkTemplate.builder(4, 2, 3, 1, 1, 0)
                .set(0, 0, 0, "minecraft:stone").set(1, 1, 2, "minecraft:chest")
                .setBlockEntityNbt(1, 1, 2, chest)
                .set(3, 1, 2, "minecraft:chest").setBlockEntityNbt(3, 1, 2, new byte[]{1, 2, 3}).build();
        var clipped = new RegionBox(1, 0, 1, 2, 1, 2);
        var turns = new ArrayList<StructureRotation>();
        var batch = source.toEditBatchWindow(-17, 63, -3, clipped, true, key -> stubBlockData(key, turns));
        assertEquals(1, batch.blockCount());
        assertEquals(1, batch.chunkCount());
        var chunk = batch.rawChunks().get(PackedPos.packChunk(-1, -1));
        var pos = BlockEditBatch.packSectionLocal(-16, 64, -1);
        assertArrayEquals(chest, chunk.blockEntitiesForSection(4).get(pos));
        var dense = source.toEditBatchWindow(-17, 63, -3, clipped, false, key -> stubBlockData(key, turns));
        assertEquals(8, dense.blockCount());
        assertThrows(UncheckedIOException.class, () -> source.toEditBatchWindow(0, 0, 0,
                new RegionBox(3, 1, 2, 3, 1, 2), true, key -> stubBlockData(key, turns)));
        assertThrows(IllegalArgumentException.class, () -> source.toEditBatchWindow(0, 0, 0,
                new RegionBox(0, 0, 0, 4, 1, 2), true, key -> stubBlockData(key, turns)));
    }

    @Test void partialBiomeColumnsDoNotExposeCallerOwnedArrays() {
        var input = new Biome[64];
        var column = new WorldEditEngine.ColumnBiome(42, input);
        assertNotSame(input, column.cells());
        assertNotSame(column.cells(), column.cells());
        assertEquals(new WorldEditEngine.ColumnBiome(42, input), column);
    }
}

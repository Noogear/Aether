package com.aether.engine.world;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.ChunkOccupancyScanner.EntityMode;
import com.aether.engine.world.ChunkOccupancyScanner.ScanRequest;
import com.aether.engine.world.ChunkOccupancyScanner.ScanResult;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ChunkOccupancyScanner} value contracts and stateless offline {@link RegionStorageProbe}
 * handling of Paper 26.3 block-state, biome, block-entity, and entity-chunk NBT layouts.
 */
final class ChunkOccupancyScannerTest {

    private static final Predicate<String> ONLY_MOBS = id -> {
        String normalized = RegionStorageProbe.normalizeMinecraftId(id);
        return !"minecraft:item".equals(normalized) && !"minecraft:arrow".equals(normalized);
    };

    @Test
    void scanRequestValidatesBoundsAndScanResultIsolatesArrays() {
        assertThrows(IllegalArgumentException.class, () -> new ScanRequest(5, 0, 4, 0, null, EntityMode.NONE, 8));
        assertThrows(IllegalArgumentException.class, () -> new ScanRequest(0, 5, 0, 4, null, EntityMode.NONE, 8));
        assertThrows(IllegalArgumentException.class, () -> new ScanRequest(0, 0, 2000, 2000, null, EntityMode.NONE, 8));
        assertThrows(IllegalArgumentException.class, () -> new ScanRequest(0, 0, 1, 1, null, EntityMode.NONE, 0));

        ScanRequest defaultReq = new ScanRequest(0, 0, 1, 1, null, EntityMode.PERSISTENT, 8);
        assertNull(defaultReq.entityFilter());

        long[] chunks = {PackedPos.packChunk(1, 2)};
        long[] orphans = {PackedPos.packChunk(3, 4)};
        ScanResult result = new ScanResult(chunks, orphans, 2, 3, 10);
        chunks[0] = 0L;
        orphans[0] = 0L;
        result.chunkKeys()[0] = 0L;
        result.orphanEntityChunkKeys()[0] = 0L;
        assertArrayEquals(new long[]{PackedPos.packChunk(1, 2)}, result.chunkKeys());
        assertArrayEquals(new long[]{PackedPos.packChunk(3, 4)}, result.orphanEntityChunkKeys());
        assertEquals(2, result.loadedInspected());
        assertEquals(3, result.diskInspected());
        assertEquals(10, result.prunedAbsent());
    }

    @Test
    void offlineProbeRecognizesEmptyVoidChunksAcrossMc263Formats() {
        assertFalse(RegionStorageProbe.isChunkOccupied(null, "minecraft:plains", true, null));

        CompoundTag emptyId = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", null, null),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        assertFalse(RegionStorageProbe.isChunkOccupied(emptyId, "minecraft:plains", true, null));

        CompoundTag emptyLegacy = chunkWithSection(
                blockStatesCompound("Name", "minecraft:void_air", null, null),
                biomesTag(new String[]{"plains"}, null)
        );
        assertFalse(RegionStorageProbe.isChunkOccupied(emptyLegacy, "minecraft:plains", true, null));

        CompoundTag emptyString = chunkWithSection(
                blockStatesString("cave_air", null),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        assertFalse(RegionStorageProbe.isChunkOccupied(emptyString, "minecraft:plains", true, null));

        CompoundTag clearedResidual = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", "minecraft:stone", new long[]{0L, 0L, 0L}),
                biomesTag(new String[]{"minecraft:plains", "minecraft:desert"}, new long[]{0L})
        );
        assertFalse(RegionStorageProbe.isChunkOccupied(clearedResidual, "minecraft:plains", true, null));
    }

    @Test
    void offlineProbeDetectsBlocksBiomesBlockEntitiesAndEmbeddedEntities() {
        CompoundTag solidSingle = chunkWithSection(
                blockStatesCompound("id", "minecraft:stone", null, null),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        assertTrue(RegionStorageProbe.isChunkOccupied(solidSingle, "minecraft:plains", false, null));

        CompoundTag solidMulti = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", "minecraft:cobblestone", new long[]{0L, 1L}),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        assertTrue(RegionStorageProbe.isChunkOccupied(solidMulti, "minecraft:plains", false, null));

        CompoundTag nonAirAtZero = chunkWithSection(
                blockStatesCompound("id", "minecraft:stone", "minecraft:air", new long[]{0L}),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        assertTrue(RegionStorageProbe.isChunkOccupied(nonAirAtZero, "minecraft:plains", false, null));

        CompoundTag customBiome = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", null, null),
                biomesTag(new String[]{"minecraft:cherry_grove"}, null)
        );
        assertTrue(RegionStorageProbe.isChunkOccupied(customBiome, "minecraft:plains", false, null));
        assertFalse(RegionStorageProbe.isChunkOccupied(customBiome, null, false, null));

        CompoundTag withBe = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", null, null),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        ListTag bes = new ListTag();
        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        bes.add(chest);
        withBe.put("block_entities", bes);
        assertTrue(RegionStorageProbe.isChunkOccupied(withBe, "minecraft:plains", false, null));

        CompoundTag withEmbeddedItem = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", null, null),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        ListTag items = new ListTag();
        CompoundTag item = new CompoundTag();
        item.putString("id", "minecraft:item");
        items.add(item);
        withEmbeddedItem.put("entities", items);
        assertFalse(RegionStorageProbe.isChunkOccupied(withEmbeddedItem, "minecraft:plains", false, null));
        assertFalse(RegionStorageProbe.isChunkOccupied(withEmbeddedItem, "minecraft:plains", true, ONLY_MOBS));
        assertTrue(RegionStorageProbe.isChunkOccupied(withEmbeddedItem, "minecraft:plains", true, null));

        CompoundTag withEmbeddedMob = chunkWithSection(
                blockStatesCompound("id", "minecraft:air", null, null),
                biomesTag(new String[]{"minecraft:plains"}, null)
        );
        ListTag ents = new ListTag();
        CompoundTag pig = new CompoundTag();
        pig.putString("id", "minecraft:pig");
        ents.add(pig);
        withEmbeddedMob.put("entities", ents);
        assertFalse(RegionStorageProbe.isChunkOccupied(withEmbeddedMob, "minecraft:plains", false, null));
        assertTrue(RegionStorageProbe.isChunkOccupied(withEmbeddedMob, "minecraft:plains", true, ONLY_MOBS));
        assertTrue(RegionStorageProbe.isChunkOccupied(withEmbeddedMob, "minecraft:plains", true, null));
    }

    @Test
    void entityChunkProbeSupportsNullAndCustomFilters() {
        CompoundTag onlyEphemeral = entityChunk("minecraft:item", "arrow");
        assertTrue(RegionStorageProbe.isEntityChunkOccupied(onlyEphemeral, null));
        assertFalse(RegionStorageProbe.isEntityChunkOccupied(onlyEphemeral, ONLY_MOBS));

        CompoundTag withVillager = entityChunk("minecraft:item", "minecraft:villager");
        assertTrue(RegionStorageProbe.isEntityChunkOccupied(withVillager, null));
        assertTrue(RegionStorageProbe.isEntityChunkOccupied(withVillager, ONLY_MOBS));

        CompoundTag empty = entityChunk();
        assertFalse(RegionStorageProbe.isEntityChunkOccupied(empty, null));
        assertFalse(RegionStorageProbe.isEntityChunkOccupied(null, null));
    }

    private static CompoundTag chunkWithSection(CompoundTag blockStates, CompoundTag biomes) {
        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) 4);
        section.put("block_states", blockStates);
        section.put("biomes", biomes);
        ListTag sections = new ListTag();
        sections.add(section);
        CompoundTag chunk = new CompoundTag();
        chunk.put("sections", sections);
        return chunk;
    }

    private static CompoundTag blockStatesCompound(
            String key, String first, String second, long[] data
    ) {
        ListTag palette = new ListTag();
        CompoundTag e0 = new CompoundTag();
        e0.putString(key, first);
        palette.add(e0);
        if (second != null) {
            CompoundTag e1 = new CompoundTag();
            e1.putString(key, second);
            palette.add(e1);
        }
        CompoundTag out = new CompoundTag();
        out.put("palette", palette);
        if (data != null) out.put("data", new LongArrayTag(data));
        return out;
    }

    private static CompoundTag blockStatesString(String first, long[] data) {
        ListTag palette = new ListTag();
        palette.add(StringTag.valueOf(first));
        CompoundTag out = new CompoundTag();
        out.put("palette", palette);
        if (data != null) out.put("data", new LongArrayTag(data));
        return out;
    }

    private static CompoundTag biomesTag(String[] names, long[] data) {
        ListTag palette = new ListTag();
        for (String name : names) palette.add(StringTag.valueOf(name));
        CompoundTag out = new CompoundTag();
        out.put("palette", palette);
        if (data != null) out.put("data", new LongArrayTag(data));
        return out;
    }

    private static CompoundTag entityChunk(String... ids) {
        ListTag list = new ListTag();
        for (String id : ids) {
            CompoundTag tag = new CompoundTag();
            tag.putString("id", id);
            list.add(tag);
        }
        CompoundTag root = new CompoundTag();
        root.put("Entities", list);
        return root;
    }
}

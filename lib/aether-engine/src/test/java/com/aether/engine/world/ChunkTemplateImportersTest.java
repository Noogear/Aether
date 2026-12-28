package com.aether.engine.world;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChunkTemplateImportersTest {
    @TempDir Path directory;

    @Test void spongeOriginNonContiguousPaletteAndPureRead() throws IOException {
        CompoundTag data = new CompoundTag();
        data.putInt("Version", 2);
        data.putShort("Width", (short) 3);
        data.putShort("Height", (short) 2);
        data.putShort("Length", (short) 3);
        data.putIntArray("Offset", new int[]{9999, 64, -8888});
        CompoundTag palette = new CompoundTag();
        palette.putInt("minecraft:air", 0);
        palette.putInt("minecraft:bedrock", 7);
        data.put("Palette", palette);
        byte[] blocks = new byte[18];
        blocks[4] = 7;
        data.putByteArray("BlockData", blocks);
        Path file = directory.resolve("island.schem");
        NbtIo.writeCompressed(data, file);
        var loaded = ChunkTemplateImporters.read(file);
        assertEquals("minecraft:bedrock", loaded.stateAt(1, 0, 1));
        assertEquals(-9999, loaded.originX());
        assertEquals(-64, loaded.originY());
        assertEquals(8888, loaded.originZ());
        assertFalse(Files.exists(directory.resolve("island.schem.aeth")));

        CompoundTag meta = new CompoundTag();
        meta.putInt("WEOffsetX", -2);
        meta.putInt("WEOffsetY", -1);
        meta.putInt("WEOffsetZ", 0);
        data.remove("Offset");
        data.put("Metadata", meta);
        NbtIo.writeCompressed(data, file);
        var withMeta = ChunkTemplateImporters.read(file);
        assertEquals(2, withMeta.originX());
        assertEquals(1, withMeta.originY());
        assertEquals(0, withMeta.originZ());

        data.putByteArray("BlockData", new byte[]{1});
        Path invalid = directory.resolve("bad.schem");
        NbtIo.writeCompressed(data, invalid);
        assertThrows(IOException.class, () -> ChunkTemplateImporters.read(invalid));
    }

    @Test void chestEncodesExplicitSlotsAndCounts() {
        byte[] encoded = ChunkTemplateImporters.chest(List.of(
                new ChunkTemplateImporters.SlotItem(0, "minecraft:ice", 2),
                new ChunkTemplateImporters.SlotItem(4, "minecraft:lava_bucket", 1)
        ));
        assertTrue(encoded.length > 0);
        assertThrows(IllegalArgumentException.class, () -> ChunkTemplateImporters.chest(List.of(
                new ChunkTemplateImporters.SlotItem(0, "minecraft:ice", 1),
                new ChunkTemplateImporters.SlotItem(0, "minecraft:sand", 1)
        )));
    }

    @Test void vanillaStructureRetainsChestData() throws IOException {
        CompoundTag data = new CompoundTag();
        data.put("size", vector(1));
        CompoundTag state = new CompoundTag();
        state.putString("Name", "minecraft:chest");
        var palette = new ListTag();
        palette.add(state);
        data.put("palette", palette);
        CompoundTag block = new CompoundTag();
        block.put("pos", vector(0));
        block.putInt("state", 0);
        var chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        block.put("nbt", chest);
        var blocks = new ListTag();
        blocks.add(block);
        data.put("blocks", blocks);
        Path file = directory.resolve("house.nbt");
        NbtIo.writeCompressed(data, file);
        var result = ChunkTemplateImporters.read(file);
        assertEquals("minecraft:chest", result.stateAt(0, 0, 0));
        assertEquals(1, result.blockEntityCount());
    }

    private static ListTag vector(int value) {
        var v = new ListTag();
        for (int i = 0; i < 3; i++) v.add(IntTag.valueOf(value));
        return v;
    }

    @Test void worldEditV2UsesAbsoluteEntityCoordinatesAndAnExternalClipboardOrigin() throws IOException {
        var data = sponge(2, new int[]{9999, 64, -8888}, 10000.25, 64.5, -8886.75);
        var meta = new CompoundTag();
        meta.putInt("WEOffsetX", -6);
        meta.putInt("WEOffsetY", 4);
        meta.putInt("WEOffsetZ", 7);
        data.put("Metadata", meta);
        var loaded = readSponge(data);
        assertEquals(6, loaded.originX());
        assertEquals(-4, loaded.originY());
        assertEquals(-7, loaded.originZ());
        var actor = loaded.content().entities().getFirst();
        assertEquals(1.25, actor.x());
        assertEquals(0.5, actor.y());
        assertEquals(1.25, actor.z());
        meta.remove("WEOffsetZ");
        assertThrows(IOException.class, () -> readSponge(data));
        meta.remove("WEOffsetX");
        meta.remove("WEOffsetY");
        var worldEdit = new CompoundTag();
        worldEdit.putIntArray("Offset", new int[]{-6, 4, 7});
        meta.put("WorldEdit", worldEdit);
        assertEquals(6, readSponge(data).originX());
    }

    @Test void standardV2AndWorldEditV3UseRelativeOffsetsAndLocalEntityPositions() throws IOException {
        for (int version : new int[]{2, 3}) {
            var data = sponge(version, new int[]{-6, 4, 7}, 1.25, 0.5, 1.25);
            if (version == 3) {
                var worldEdit = new CompoundTag();
                worldEdit.putIntArray("Origin", new int[]{10005, 60, -8895});
                var meta = new CompoundTag();
                meta.put("WorldEdit", worldEdit);
                data.put("Metadata", meta);
            }
            var loaded = readSponge(data);
            assertEquals(6, loaded.originX());
            assertEquals(-4, loaded.originY());
            assertEquals(-7, loaded.originZ());
            var actor = loaded.content().entities().getFirst();
            assertEquals(1.25, actor.x());
            assertEquals(0.5, actor.y());
            assertEquals(1.25, actor.z());
            data.remove("Offset");
            assertEquals(0, readSponge(data).originX());
        }
    }

    @Test void worldEditV3AbsolutePaintingAttachmentIsRelativeToMinimumCorner() throws IOException {
        var root = sponge(3, new int[]{-6, 4, 7}, 1, 0.5, 0.03125);
        var worldEdit = new CompoundTag();
        worldEdit.putIntArray("Origin", new int[]{10005, 60, -8895});
        var meta = new CompoundTag();
        meta.put("WorldEdit", worldEdit);
        root.put("Metadata", meta);
        var wrapper = root.getListOrEmpty("Entities").getCompoundOrEmpty(0);
        wrapper.putString("Id", "minecraft:painting");
        wrapper.getCompoundOrEmpty("Data").putIntArray("block_pos", new int[]{9999, 64, -8888});
        var actor = readSponge(root).content().entities().getFirst();
        var entity = TemplateNbt.entity(actor.snapshot());
        TemplateNbt.position(entity, actor.x() - 16, actor.y() + 77, actor.z() - 32);
        assertArrayEquals(new int[]{-16, 77, -32}, entity.getIntArray("block_pos").orElseThrow());
    }

    private ChunkTemplate readSponge(CompoundTag data) throws IOException {
        var path = directory.resolve("worldedit.schem");
        NbtIo.writeCompressed(data, path);
        return ChunkTemplateImporters.read(path);
    }

    private static CompoundTag sponge(int version, int[] offset, double x, double y, double z) {
        var root = new CompoundTag();
        root.putInt("Version", version);
        root.putShort("Width", (short) 2);
        root.putShort("Height", (short) 1);
        root.putShort("Length", (short) 2);
        root.putIntArray("Offset", offset);
        var blocks = version == 2 ? root : new CompoundTag();
        if (version == 3) root.put("Blocks", blocks);
        var palette = new CompoundTag();
        palette.putInt("minecraft:stone", 0);
        blocks.put("Palette", palette);
        blocks.putByteArray(version == 2 ? "BlockData" : "Data", new byte[4]);
        var entity = new CompoundTag();
        entity.putString("Id", "minecraft:pig");
        var pos = new ListTag();
        pos.add(DoubleTag.valueOf(x));
        pos.add(DoubleTag.valueOf(y));
        pos.add(DoubleTag.valueOf(z));
        entity.put("Pos", pos);
        if (version == 3) entity.put("Data", new CompoundTag());
        var entities = new ListTag();
        entities.add(entity);
        root.put("Entities", entities);
        return root;
    }
}

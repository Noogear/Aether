package com.aether.engine.world;

import net.minecraft.nbt.CompoundTag;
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
}

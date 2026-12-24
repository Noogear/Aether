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

import static org.junit.jupiter.api.Assertions.*;

class ChunkTemplateImportersTest {
    @TempDir Path directory;

    @Test void spongeCacheAndInvalidPalette() throws IOException {
        CompoundTag data = new CompoundTag();
        data.putInt("Version", 2);
        for (String key : new String[]{"Width", "Height", "Length"}) data.putShort(key, (short) 1);
        CompoundTag palette = new CompoundTag();
        palette.putInt("minecraft:bedrock", 0);
        data.put("Palette", palette);
        data.putByteArray("BlockData", new byte[]{0});
        Path file = directory.resolve("island.schem");
        NbtIo.writeCompressed(data, file);
        assertEquals("minecraft:bedrock", ChunkTemplateImporters.read(file).stateAt(0, 0, 0));
        assertTrue(Files.isRegularFile(directory.resolve("island.schem.aeth")));
        assertEquals("minecraft:bedrock", ChunkTemplateImporters.read(file).stateAt(0, 0, 0));
        data.putByteArray("BlockData", new byte[]{1});
        Path invalid = directory.resolve("bad.schem");
        NbtIo.writeCompressed(data, invalid);
        assertThrows(IOException.class, () -> ChunkTemplateImporters.read(invalid));
        assertFalse(Files.exists(directory.resolve("bad.schem.aeth")));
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

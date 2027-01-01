package com.aether.engine.world;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.TagParser;
import org.bukkit.Location;
import org.bukkit.block.structure.StructureRotation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class ChunkTemplateContentTest {
    @TempDir Path folder;

    @Test void layerRoundTripAndQuarterTurnInBothFormats() throws IOException {
        String[] cells = {"minecraft:plains", "minecraft:desert", "minecraft:ocean", "minecraft:forest",
                "minecraft:beach", "minecraft:badlands"};
        var actor = TemplateContent.Actor.fromSnapshot(1.75, 0.25, 0.5, 15, 20,
                "{id:'minecraft:cow',UUID:[I;1,2,3,4],Pos:[1d,2d,3d],Passengers:[{id:'minecraft:chicken',UUID:[I;4,3,2,1]}]}");
        assertFalse(actor.snapshot().contains("UUID"));
        assertFalse(actor.snapshot().contains("Pos"));
        var t = ChunkTemplate.builder(3, 1, 2, 4, -1, 1).set(1, 0, 0, "minecraft:chest")
                .setBlockEntityNbt(1, 0, 0, ChunkTemplateImporters.chest(List.of()))
                .build().withContent(new TemplateContent(false, cells, List.of(actor)));
        cells[1] = "mutated";
        var rotated = t.rotate(StructureRotation.CLOCKWISE_90, (state, ignored) -> state);
        Path file = folder.resolve("roundtrip.schem");
        Files.write(file, SpongeTemplate.encode(rotated, 5000));
        for (var t2 : List.of(ChunkTemplateImporters.read(file), ChunkTemplate.fromLz4Bytes(rotated.toLz4Bytes()))) {
            assertEquals(2, t2.sizeX());
            assertEquals(3, t2.sizeZ());
            assertEquals(0, t2.originX());
            assertEquals(-1, t2.originY());
            assertEquals(4, t2.originZ());
            assertEquals("minecraft:chest", t2.stateAt(1, 0, 1));
            assertNotNull(t2.blockEntityNbtAt(1, 0, 1));
            assertFalse(t2.content().saveAir());
            assertEquals("minecraft:desert", t2.content().biome(3));
            var a = t2.content().entities().getFirst();
            assertEquals(1.5, a.x());
            assertEquals(1.75, a.z());
            assertEquals(105, a.yaw());
            assertEquals(20, a.pitch());
            assertTrue(a.snapshot().contains("minecraft:chicken"));
        }
    }

    @Test void sparseExportsMarkIgnoredCellsAndNativeFilesRetainTheAirPolicy() throws IOException {
        var base = ChunkTemplate.builder(2, 1, 1, 0, 0, 0).set(1, 0, 0, "minecraft:stone").build();
        var sparse = base.withContent(new TemplateContent(false, null, List.of()));
        Path path = folder.resolve("sparse.aeth");
        sparse.saveToFile(path);
        assertFalse(ChunkTemplate.loadFromFile(path).content().saveAir());
        Path schematic = folder.resolve("sparse.schem");
        Files.write(schematic, SpongeTemplate.encode(sparse, 5000));
        var loaded = ChunkTemplateImporters.read(schematic);
        assertEquals("minecraft:structure_void", loaded.stateAt(0, 0, 0));
        assertEquals("minecraft:stone", loaded.stateAt(1, 0, 0));
        Files.write(schematic, SpongeTemplate.encode(base, 5000));
        assertEquals("minecraft:air", ChunkTemplateImporters.read(schematic).stateAt(0, 0, 0));
    }

    @Test void allRotationsKeepBiomeAndEntityCoordinatesAlignedWithTheBlock() {
        var actor = new TemplateContent.Actor(0.5, 0, 1.5, 30, -45, "{id:'minecraft:pig'}");
        var biomes = new String[]{"a", "b", "c", "d", "e", "f"};
        var source = ChunkTemplate.builder(3, 1, 2, 0, 0, 1).set(0, 0, 1, "minecraft:bedrock")
                .build().withContent(new TemplateContent(true, biomes, List.of(actor)));
        for (var turn : StructureRotation.values()) {
            var rotated = source.rotate(turn, (state, ignored) -> state);
            var a = rotated.content().entities().getFirst();
            int x = (int) a.x(), z = (int) a.z();
            assertEquals("minecraft:bedrock", rotated.stateAt(x, 0, z));
            assertEquals("d", rotated.content().biome(z * rotated.sizeX() + x));
            assertEquals(x, rotated.originX());
            assertEquals(z, rotated.originZ());
        }
    }

    @Test void v2ColumnBiomesRepeatAtEveryHeightAndBadOffsetsAreRejected() throws IOException {
        var root = new CompoundTag();
        root.putInt("Version", 2);
        root.putShort("Width", (short) 2);
        root.putShort("Height", (short) 3);
        root.putShort("Length", (short) 1);
        var states = new CompoundTag();
        states.putInt("minecraft:stone", 0);
        root.put("Palette", states);
        root.putByteArray("BlockData", new byte[6]);
        var biomes = new CompoundTag();
        biomes.putInt("minecraft:plains", 0);
        biomes.putInt("minecraft:desert", 130);
        root.put("BiomePalette", biomes);
        root.putByteArray("BiomeData", new byte[]{0, (byte) 130, 1});
        root.putIntArray("Offset", new int[]{1, -2, 3});
        var file = folder.resolve("v2.schem");
        NbtIo.writeCompressed(root, file);
        var loaded = ChunkTemplateImporters.read(file);
        for (int i = 0; i < 6; i++) {
            assertEquals(i % 2 == 0 ? "minecraft:plains" : "minecraft:desert", loaded.content().biome(i));
        }
        root.putIntArray("Offset", new int[]{Integer.MIN_VALUE, 0, 0});
        NbtIo.writeCompressed(root, file);
        assertThrows(IOException.class, () -> ChunkTemplateImporters.read(file));
        root.putIntArray("Offset", new int[]{0});
        NbtIo.writeCompressed(root, file);
        assertThrows(IOException.class, () -> ChunkTemplateImporters.read(file));
    }

    @Test void rewritingBothSignSidesPreservesActionsAndCachedTemplate() throws IOException {
        var sign = new CompoundTag();
        sign.putString("id", "minecraft:hanging_sign");
        var rich = new CompoundTag();
        rich.putString("text", "Hello <owner>");
        rich.putString("click_event", "<owner>");
        var nested = new ListTag();
        nested.add(StringTag.valueOf("<player>"));
        rich.put("extra", nested);
        var lines = new ListTag();
        lines.add(rich);
        var face = new CompoundTag();
        face.put("messages", lines);
        face.put("filtered_messages", nested);
        sign.put("front_text", face);
        sign.put("back_text", face.copy());
        var t = ChunkTemplate.builder(1, 1, 1, 0, 0, 0).set(0, 0, 0, "minecraft:oak_hanging_sign")
                .setBlockEntityNbt(0, 0, 0, ChunkTemplateImporters.encode(sign)).build();
        var next = t.withSignText(s -> s.replace("<owner>", "Alex").replace("<player>", "Steve"));
        assertSame(t, t.withSignText(s -> s));
        assertEquals(sign, TemplateNbt.decode(t.blockEntityNbtAt(0, 0, 0)));
        var rewritten = TemplateNbt.decode(next.blockEntityNbtAt(0, 0, 0));
        for (String key : List.of("front_text", "back_text")) {
            var side = rewritten.getCompoundOrEmpty(key);
            var message = side.getListOrEmpty("messages").getCompoundOrEmpty(0);
            assertEquals("Hello Alex", message.getStringOr("text", ""));
            assertEquals("<owner>", message.getStringOr("click_event", ""));
            assertEquals("Steve", side.getListOrEmpty("filtered_messages").getStringOr(0, ""));
            assertEquals("Steve", message.getListOrEmpty("extra").getStringOr(0, ""));
        }
    }

    @Test void invalidDimensionsEntitiesAndCorruptPayloadsAreRejected() throws IOException {
        var t = ChunkTemplate.builder(1, 1, 1, 0, 0, 0).build();
        var invalid = new TemplateContent.Actor(1, 0, 0, 0, 0, "{id:'minecraft:cow'}");
        assertThrows(IllegalArgumentException.class, () -> t.withContent(new TemplateContent(true, null, List.of(invalid))));
        assertThrows(IllegalArgumentException.class, () -> t.withContent(new TemplateContent(true, new String[0], List.of())));
        var bytes = t.toLz4Bytes();
        bytes[6] = 127;
        assertThrows(IOException.class, () -> ChunkTemplate.fromLz4Bytes(bytes));
    }

    @Test void selectiveInventoryRestorePreservesNeighborAndOriginal() throws IOException {
        var chest = new net.minecraft.nbt.CompoundTag();
        chest.putString("id", "minecraft:chest");
        chest.putString("LootTable", "minecraft:test");
        chest.put("Items", new net.minecraft.nbt.ListTag());
        var bytes = ChunkTemplateImporters.encode(chest);
        var template = ChunkTemplate.builder(2, 3, 2, 0, 0, 0).set(1, 1, 1, "minecraft:chest")
                .set(1, 2, 1, "minecraft:chest").setBlockEntityNbt(1, 1, 1, bytes).setBlockEntityNbt(1, 2, 1, bytes).build();
        var cleared = template.clearInventories((x, y, z) -> x == 1 && y == 2 && z == 1);
        assertEquals(chest, TemplateNbt.decode(template.blockEntityNbtAt(1, 2, 1)));
        assertEquals(chest, TemplateNbt.decode(cleared.blockEntityNbtAt(1, 1, 1)));
        var filtered = TemplateNbt.decode(cleared.blockEntityNbtAt(1, 2, 1));
        assertEquals("minecraft:chest", filtered.getStringOr("id", ""));
        org.junit.jupiter.api.Assertions.assertFalse(filtered.contains("Items") || filtered.contains("LootTable"));
    }

    @Test void normalizedStatesRemainAddressableAfterSpongeExport() throws IOException {
        var t = ChunkTemplate.builder(2, 1, 1, 0, 0, 0)
                .set(0, 0, 0, "minecraft:oak_log")
                .set(1, 0, 0, "minecraft:oak_log[axis=y]").build()
                .rotate(StructureRotation.CLOCKWISE_180, (state, rotation) -> "minecraft:oak_log[axis=y]");
        Path file = folder.resolve("normalized.schem");
        Files.write(file, SpongeTemplate.encode(t, 5000));
        var result = ChunkTemplateImporters.read(file);
        assertEquals(result.stateAt(0, 0, 0), result.stateAt(1, 0, 0));
        assertEquals("minecraft:oak_log[axis=y]", result.stateAt(1, 0, 0));
    }

    @Test void rotatedFramesAndPassengersLoseTheirOriginalWorldAndRetainRelativeHeading() throws IOException {
        var tag = TemplateNbt.entity(TemplateNbt.rotate("""
                {id:"minecraft:item_frame",Facing:2b,block_pos:[I;25,70,41],Pos:[25d,70d,41d],Rotation:[180f,0f],
                    Passengers:[{id:"minecraft:chicken",Rotation:[30f,10f],UUID:[I;1,2,3,4]}]}
                """, StructureRotation.CLOCKWISE_90));
        assertFalse(tag.contains("Pos"));
        assertEquals(5, tag.getIntOr("Facing", -1));
        var passenger = (CompoundTag) tag.getListOrEmpty("Passengers").getFirst();
        assertFalse(passenger.contains("UUID"));
        assertEquals(120, passenger.getListOrEmpty("Rotation").getFloatOr(0, -1));
        TemplateNbt.position(tag, -0.75, 80.2, 3.5);
        assertArrayEquals(new int[]{-1, 80, 3}, tag.getIntArray("block_pos").orElseThrow());
        assertEquals(3.5, tag.getListOrEmpty("Pos").getDouble(2).orElseThrow());
    }

    @Test void evenPaintingKeepsItsAttachmentAcrossRotationAndBothTemplateFormats() throws IOException {
        var painting = TemplateContent.Actor.fromSnapshot(1, 1, 0.03125, 0, 0, """
                {id:"minecraft:painting",facing:0b,block_pos:[I;10,70,4],Pos:[11d,71d,4.03125d]}
                """);
        var source = ChunkTemplate.builder(4, 3, 4, 0, 0, 0).build()
                .withContent(new TemplateContent(true, null, List.of(painting)));
        var file = folder.resolve("painting.schem");
        for (var turn : StructureRotation.values()) {
            var rotated = source.rotate(turn, (state, ignored) -> state);
            var expected = switch (turn) {
                case NONE -> new int[]{-32, 60, 16};
                case CLOCKWISE_90 -> new int[]{-29, 60, 16};
                case CLOCKWISE_180 -> new int[]{-29, 60, 19};
                case COUNTERCLOCKWISE_90 -> new int[]{-32, 60, 19};
            };
            Files.write(file, SpongeTemplate.encode(rotated, 5000));
            for (var template : List.of(rotated, ChunkTemplateImporters.read(file),
                    ChunkTemplate.fromLz4Bytes(rotated.toLz4Bytes()))) {
                var actor = template.content().entities().getFirst();
                var tag = TemplateNbt.entity(actor.snapshot());
                TemplateNbt.position(tag, actor.x() - 32, actor.y() + 60, actor.z() + 16);
                assertArrayEquals(expected, tag.getIntArray("block_pos").orElseThrow());
                assertFalse(tag.contains("aether:attachment_delta"));
            }
        }
    }

    @Test void floorAndCeilingFramesRotateInOppositeDirectionsWhileWallItemsKeepTheirRoll() throws IOException {
        for (int face : new int[]{0, 1, 2}) {
            String snbt = "{id:'minecraft:glow_item_frame',Facing:" + face + "b,ItemRotation:7b}";
            var rotated = TemplateNbt.entity(TemplateNbt.rotate(snbt, StructureRotation.CLOCKWISE_90));
            assertEquals(face == 0 ? 5 : face == 1 ? 1 : 7, rotated.getIntOr("ItemRotation", -1));
            var reverse = TemplateNbt.entity(TemplateNbt.rotate(rotated.toString(), StructureRotation.COUNTERCLOCKWISE_90));
            assertEquals(7, reverse.getIntOr("ItemRotation", -1));
            assertEquals(face, reverse.getIntOr("Facing", -1));
        }
    }

    @Test void fullCaptureRemovesIdentitiesWithoutLosingHangingData() throws Exception {
        var data = TagParser.parseCompoundFully("""
                {id:"minecraft:item_frame",UUID:[I;4,3,2,1],WorldUUIDLeast:5L,WorldUUIDMost:6L,
                 Pos:[1.5d,71.5d,3.03125d],block_pos:[I;1,71,3],Facing:3b,Item:{id:"minecraft:stone"},
                 Passengers:[{id:"minecraft:chicken",UUID:[I;4,3,2,1]}]}
                """);
        TemplateNbt.clearCapturedIdentity(data);
        assertFalse(data.toString().contains("UUID"));
        assertArrayEquals(new int[]{1, 71, 3}, data.getIntArray("block_pos").orElseThrow());
        assertEquals(1.5, data.getListOrEmpty("Pos").getDouble(0).orElseThrow());
        assertEquals(3, data.getIntOr("Facing", -1));
        assertEquals("minecraft:stone", data.getCompoundOrEmpty("Item").getStringOr("id", ""));
    }

    @Test void paintingSpawnUsesAttachmentInsteadOfCenterAndRejectsFarawayAnchors() {
        var center = new Location(null, -16, 80, -4.96875, 90, 0);
        var spawn = TemplateNbt.attachmentLocation(new BlockPos(-17, 79, -5), center);
        assertEquals(-16.5, spawn.getX());
        assertEquals(79.5, spawn.getY());
        assertEquals(-4.5, spawn.getZ());
        assertEquals(90, spawn.getYaw());
        assertThrows(IllegalArgumentException.class, () -> TemplateNbt.attachmentLocation(BlockPos.ZERO, center));
    }

    @Test void attachedDataWithoutAnAnchorDefaultsToTargetBlock() throws IOException {
        var tag = TemplateNbt.entity("{id:'minecraft:painting',facing:0b}");
        TemplateNbt.position(tag, -0.5, 65.5, 8.03125);
        assertArrayEquals(new int[]{-1, 65, 8}, tag.getIntArray("block_pos").orElseThrow());
    }
}

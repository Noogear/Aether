package com.aether.engine.world;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class SpongeTemplate {
    private SpongeTemplate() {}

    static ChunkTemplate withMojangEntities(ChunkTemplate t, CompoundTag root) throws IOException {
        List<TemplateContent.Actor> actors = entities(root.getListOrEmpty("entities"), true, SpongeCoordinates.LOCAL);
        return actors.isEmpty() ? t : attach(t, true, null, actors);
    }

    static ChunkTemplate content(ChunkTemplate t, CompoundTag root, int version,
                                 SpongeCoordinates coordinates) throws IOException {
        boolean saveAir = root.getCompoundOrEmpty("Metadata").getBooleanOr("AetherSaveAir", true);
        var actors = entities(root.getListOrEmpty("Entities"), false, coordinates);
        if (version == 2 && root.contains("BiomeData")) {
            String[] palette = ChunkTemplateImporters.palette(root.getCompoundOrEmpty("BiomePalette"));
            String[] cells = new String[t.volume()];
            int area = t.sizeX() * t.sizeZ();
            byte[] data = root.getByteArray("BiomeData").orElseThrow(IOException::new);
            ChunkTemplateImporters.decode(data, palette, area, (name, index) -> cells[index] = name);
            for (int i = area; i < cells.length; i += area) System.arraycopy(cells, 0, cells, i, area);
            return attach(t, saveAir, cells, actors);
        }
        if (version == 3 && root.contains("Biomes")) {
            CompoundTag tag = root.getCompound("Biomes").orElseThrow(IOException::new);
            String[] palette = ChunkTemplateImporters.palette(tag.getCompoundOrEmpty("Palette"));
            String[] cells = new String[t.volume()];
            byte[] data = tag.getByteArray("Data").orElseThrow(IOException::new);
            ChunkTemplateImporters.decode(data, palette, cells.length, (name, index) -> cells[index] = name);
            return attach(t, saveAir, cells, actors);
        }
        return saveAir && actors.isEmpty() ? t : attach(t, saveAir, null, actors);
    }

    private static ChunkTemplate attach(ChunkTemplate t, boolean air, String @Nullable [] biomes,
                                         List<TemplateContent.Actor> actors) throws IOException {
        try {
            return t.withContent(new TemplateContent(air, biomes, actors));
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid schematic content", ex);
        }
    }

    private static List<TemplateContent.Actor> entities(ListTag list, boolean mojang,
                                                         SpongeCoordinates coordinates) throws IOException {
        if (list.isEmpty()) return List.of();
        if (list.size() > 65_536) throw new IOException("Excessive entity count");
        List<TemplateContent.Actor> actors = new ArrayList<>(list.size());
        for (Tag tag : list) {
            if (!(tag instanceof CompoundTag wrapper)) throw new IOException("Malformed entity");
            var pos = wrapper.getListOrEmpty(mojang ? "pos" : "Pos");
            if (pos.size() != 3) throw new IOException("Invalid entity coordinates");
            var data = wrapper.getCompound(mojang ? "nbt" : "Data").orElse(wrapper).copy();
            if (!mojang) {
                data.remove("Id");
                data.putString("id", wrapper.getString("Id").orElseThrow(IOException::new));
            }
            var min = coordinates.entityBase();
            double x = pos.getDouble(0).orElseThrow(IOException::new) - min.x();
            double y = pos.getDouble(1).orElseThrow(IOException::new) - min.y();
            double z = pos.getDouble(2).orElseThrow(IOException::new) - min.z();
            var base = coordinates.attachmentBase();
            if (mojang) readAttachment(wrapper, data);
            TemplateNbt.stripIdentity(data, x + base.x(), y + base.y(), z + base.z());
            ListTag rotation = data.getListOrEmpty("Rotation");
            actors.add(new TemplateContent.Actor(x, y, z, rotation.getFloatOr(0, 0),
                    rotation.getFloatOr(1, 0), data.toString()));
        }
        return actors;
    }

    private static void readAttachment(CompoundTag wrapper, CompoundTag data) throws IOException {
        if (!data.contains("block_pos") || !wrapper.contains("blockPos")) return;
        var anchor = wrapper.getListOrEmpty("blockPos");
        if (anchor.size() != 3) throw new IOException("Invalid structure attachment");
        data.remove("Pos");
        data.putIntArray("block_pos", new int[]{anchor.getInt(0).orElseThrow(IOException::new),
                anchor.getInt(1).orElseThrow(IOException::new), anchor.getInt(2).orElseThrow(IOException::new)});
    }

    static byte[] encode(ChunkTemplate template, int dataVersion) throws IOException {
        var root = new CompoundTag();
        var t = layers(template);
        root.put("Schematic", t);
        t.putInt("Version", 3);
        t.putInt("DataVersion", dataVersion);
        dimension(t, "Width", template.sizeX());
        dimension(t, "Height", template.sizeY());
        dimension(t, "Length", template.sizeZ());
        t.putIntArray("Offset", new int[]{-template.originX(), -template.originY(), -template.originZ()});
        var blocks = new CompoundTag();
        t.put("Blocks", blocks);
        var palette = new CompoundTag();
        blocks.put("Palette", palette);
        blocks.putByteArray("Data", blockData(template, palette));
        blocks.put("BlockEntities", blockEntities(template));
        var out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(root, out);
        return out.toByteArray();
    }

    // Native rotation can normalize distinct source spellings to the same state. Reindex before writing any ids.
    private static byte[] blockData(ChunkTemplate template, CompoundTag palette) throws IOException {
        var states = template.rawPalette();
        int[] exports = new int[states.length];
        int count = 0;
        boolean sparse = !template.content().saveAir();
        for (int i = 0; i < states.length; i++) {
            String state = sparse && ChunkTemplate.isAirState(states[i]) ? "minecraft:structure_void" : states[i];
            int known = palette.getIntOr(state, -1);
            if (known == -1) {
                if (count == 65_536) throw new IOException("Sponge block palette too large");
                known = count++;
                palette.putInt(state, known);
            }
            exports[i] = known;
        }
        var bytes = new ByteArrayOutputStream(template.volume());
        for (int id : template.rawIndices()) writeId(bytes, exports[id]);
        return bytes.toByteArray();
    }

    private static void dimension(CompoundTag root, String key, int size) throws IOException {
        if (size > 65_535) throw new IOException("Sponge dimension exceeds unsigned short: " + key);
        root.putShort(key, (short) size);
    }

    private static ListTag blockEntities(ChunkTemplate t) throws IOException {
        var result = new ListTag();
        var entries = t.rawBlockEntities();
        if (entries == null) return result;
        for (var it = entries.int2ObjectEntrySet().fastIterator(); it.hasNext();) {
            var entry = it.next();
            int idx = entry.getIntKey();
            CompoundTag data = TemplateNbt.decode(entry.getValue());
            data.remove("x");
            data.remove("y");
            data.remove("z");
            CompoundTag wrapped = wrap(data);
            wrapped.putIntArray("Pos", new int[]{idx % t.sizeX(), idx / (t.sizeX() * t.sizeZ()), idx / t.sizeX() % t.sizeZ()});
            result.add(wrapped);
        }
        return result;
    }

    static CompoundTag layers(ChunkTemplate template) throws IOException {
        var root = new CompoundTag();
        var content = template.content();
        if (!content.saveAir()) {
            var meta = new CompoundTag();
            meta.putBoolean("AetherSaveAir", false);
            root.put("Metadata", meta);
        }
        if (content.hasBiomes()) root.put("Biomes", biomes(template));
        if (!content.entities().isEmpty()) {
            var entities = new ListTag();
            for (var actor : content.entities()) {
                CompoundTag data = TemplateNbt.entity(actor.snapshot());
                ListTag facing = new ListTag();
                facing.add(FloatTag.valueOf(actor.yaw()));
                facing.add(FloatTag.valueOf(actor.pitch()));
                data.put("Rotation", facing);
                TemplateNbt.position(data, actor.x(), actor.y(), actor.z());
                var pos = data.getListOrEmpty("Pos");
                data.remove("Pos");
                var wrapped = wrap(data);
                wrapped.put("Pos", pos);
                entities.add(wrapped);
            }
            root.put("Entities", entities);
        }
        return root;
    }

    private static CompoundTag wrap(CompoundTag data) throws IOException {
        var wrapper = new CompoundTag();
        wrapper.putString("Id", data.getString("id").orElseThrow(IOException::new));
        data.remove("id");
        wrapper.put("Data", data);
        return wrapper;
    }

    private static CompoundTag biomes(ChunkTemplate t) throws IOException {
        var palette = new CompoundTag();
        Object2IntOpenHashMap<String> ids = new Object2IntOpenHashMap<>();
        ids.defaultReturnValue(-1);
        var bytes = new ByteArrayOutputStream(t.volume());
        for (int i = 0; i < t.volume(); i++) {
            String key = t.content().biome(i);
            int id = ids.getInt(key);
            if (id < 0) {
                id = ids.size();
                if (id >= 65_536) throw new IOException("Sponge biome palette too large");
                ids.put(key, id);
                palette.putInt(key, id);
            }
            writeId(bytes, id);
        }
        var biomes = new CompoundTag();
        biomes.put("Palette", palette);
        biomes.putByteArray("Data", bytes.toByteArray());
        return biomes;
    }

    private static void writeId(ByteArrayOutputStream stream, int id) {
        while (id >= 128) {
            stream.write(id | 128);
            id >>>= 7;
        }
        stream.write(id);
    }
}

package com.aether.engine.world;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Rotation;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.entity.CraftEntitySnapshot;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.EntityType;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

final class TemplateNbt {
    private TemplateNbt() {}

    static CompoundTag decode(byte[] encoded) throws IOException {
        if (encoded.length < 4 || encoded[0] != Tag.TAG_COMPOUND) throw new IOException("Expected a block entity compound");
        var input = new DataInputStream(new ByteArrayInputStream(encoded));
        CompoundTag tag = NbtIo.read(input, NbtAccounter.create(2L << 20));
        if (input.available() != 0) throw new IOException("Trailing block entity data");
        return tag;
    }

    static void validateBlock(byte[] bytes, BlockData state) {
        try {
            String name = decode(bytes).getString("id").orElseThrow(() -> new IOException("Missing block entity id"));
            if (state instanceof CraftBlockData data) {
                var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(Identifier.parse(name));
                if (type == null || !type.isValid(data.getState())) throw new IOException("Invalid block entity " + name);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static CompoundTag entity(String snbt) throws IOException {
        try {
            CompoundTag data = TagParser.parseCompoundFully(snbt);
            stripIdentity(data);
            return data;
        } catch (CommandSyntaxException error) {
            throw new IOException("Invalid template entity", error);
        }
    }

    static void stripIdentity(CompoundTag data) throws IOException {
        if (data.getStringOr("id", "").isBlank()) throw new IOException("Missing entity id");
        if (data.contains("Passengers") && data.getList("Passengers").isEmpty()) throw new IOException("Invalid passenger list");
        data.remove("UUID");
        data.remove("Pos");
        data.remove("WorldUUIDMost");
        data.remove("WorldUUIDLeast");
        data.remove("Paper.Origin");
        data.remove("Paper.OriginWorld");
        if (data.contains("block_pos")) data.putIntArray("block_pos", new int[3]);
        for (Tag sub : data.getListOrEmpty("Passengers")) {
            if (!(sub instanceof CompoundTag child)) throw new IOException("Invalid passenger");
            stripIdentity(child);
        }
    }

    static EntitySnapshot at(TemplateContent.Actor actor, double x, double y, double z, Predicate<EntityType> allowed) {
        try {
            var data = entity(actor.snapshot());
            ListTag angles = new ListTag();
            angles.add(FloatTag.valueOf(actor.yaw()));
            angles.add(FloatTag.valueOf(actor.pitch()));
            data.put("Rotation", angles);
            return place(data, x, y, z, allowed);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static EntitySnapshot place(CompoundTag data, double x, double y, double z, Predicate<EntityType> allowed) {
        position(data, x, y, z);
        for (Tag tag : data.getListOrEmpty("Passengers")) place((CompoundTag) tag, x, y, z, allowed);
        var snapshot = CraftEntitySnapshot.create(data);
        if (snapshot == null || !allowed.test(snapshot.getEntityType())) {
            throw new IllegalArgumentException("Unknown or excluded template entity " + data.getStringOr("id", ""));
        }
        return snapshot;
    }

    static void position(CompoundTag data, double x, double y, double z) {
        var position = new ListTag();
        position.add(DoubleTag.valueOf(x));
        position.add(DoubleTag.valueOf(y));
        position.add(DoubleTag.valueOf(z));
        data.put("Pos", position);
        if (data.contains("block_pos")) {
            data.putIntArray("block_pos", new int[]{(int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)});
        }
    }

    static String rotate(String snapshot, StructureRotation turn) {
        try {
            var data = entity(snapshot);
            rotate(data, Rotation.valueOf(turn.name()));
            return data.toString();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void rotate(CompoundTag data, Rotation rotation) {
        var angle = data.getListOrEmpty("Rotation");
        if (!angle.isEmpty()) {
            int delta = switch (rotation) {
                case CLOCKWISE_90 -> 90;
                case CLOCKWISE_180 -> 180;
                case COUNTERCLOCKWISE_90 -> -90;
                case NONE -> 0;
            };
            angle.set(0, FloatTag.valueOf(angle.getFloatOr(0, 0) + delta));
        }
        String type = data.getStringOr("id", "");
        if ("minecraft:item_frame".equals(type) || "minecraft:glow_item_frame".equals(type)) {
            var face = Direction.from3DDataValue(data.getIntOr("Facing", 0));
            data.putByte("Facing", (byte) rotation.rotate(face).get3DDataValue());
        } else if ("minecraft:painting".equals(type)) {
            var face = Direction.from2DDataValue(data.getIntOr("facing", 0));
            data.putByte("facing", (byte) rotation.rotate(face).get2DDataValue());
        }
        for (Tag child : data.getListOrEmpty("Passengers")) rotate((CompoundTag) child, rotation);
    }

    static Int2ObjectOpenHashMap<byte[]> signs(ChunkTemplate t, Int2ObjectOpenHashMap<byte[]> source,
                                                UnaryOperator<String> rewrite) {
        var result = source;
        try {
            for (var it = source.int2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var entry = it.next();
                String state = t.rawPalette()[t.rawIndices()[entry.getIntKey()]];
                if (!state.contains("_sign")) continue;
                var tag = decode(entry.getValue());
                String id = tag.getStringOr("id", "");
                if (!"minecraft:sign".equals(id) && !"minecraft:hanging_sign".equals(id)) continue;
                boolean front = editSide(tag.getCompoundOrEmpty("front_text"), rewrite);
                boolean back = editSide(tag.getCompoundOrEmpty("back_text"), rewrite);
                if (!front && !back) continue;
                if (result == source) result = source.clone();
                result.put(entry.getIntKey(), ChunkTemplateImporters.encode(tag));
            }
            return result;
        } catch (IOException ex) {
            throw new UncheckedIOException("Invalid sign data", ex);
        }
    }

    private static boolean editSide(CompoundTag side, UnaryOperator<String> rewrite) {
        boolean changed = edit(side.getListOrEmpty("messages"), rewrite);
        return edit(side.getListOrEmpty("filtered_messages"), rewrite) || changed;
    }

    private static boolean edit(ListTag lines, UnaryOperator<String> rewrite) {
        boolean changed = false;
        for (int i = 0; i < lines.size(); i++) {
            Tag line = lines.get(i);
            if (line instanceof StringTag value) {
                String text = rewrite.apply(value.value());
                if (!text.equals(value.value())) {
                    lines.set(i, StringTag.valueOf(text));
                    changed = true;
                }
            } else if (line instanceof CompoundTag component) {
                String old = component.getStringOr("text", "");
                String text = rewrite.apply(old);
                if (!text.equals(old)) {
                    component.putString("text", text);
                    changed = true;
                }
                changed |= edit(component.getListOrEmpty("extra"), rewrite);
            } else if (line instanceof ListTag nested) {
                changed |= edit(nested, rewrite);
            }
        }
        return changed;
    }
}

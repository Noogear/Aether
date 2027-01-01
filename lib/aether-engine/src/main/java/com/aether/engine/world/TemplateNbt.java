package com.aether.engine.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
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
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.storage.TagValueOutput;
import org.bukkit.Location;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftEntitySnapshot;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

final class TemplateNbt {
    private static final String ANCHOR = "aether:attachment_delta";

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

    static @Nullable EntitySnapshot captureHanging(Entity entity) {
        var handle = ((CraftEntity) entity).getHandle();
        TickThread.ensureTickThread(handle, "Hanging entity capture requires its region thread");
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, handle.registryAccess());
        // BlockAttachedEntity writes its subclass data only when the position flag is true.
        if (!handle.saveAsPassenger(output, true, false, false)) return null;
        var data = output.buildResult();
        clearCapturedIdentity(data);
        return CraftEntitySnapshot.create(data, entity.getType());
    }

    static void clearCapturedIdentity(CompoundTag data) {
        removeIdentity(data);
        for (Tag tag : data.getListOrEmpty("Passengers")) clearCapturedIdentity((CompoundTag) tag);
    }

    static CompoundTag entity(String snbt) throws IOException {
        try {
            CompoundTag data = TagParser.parseCompoundFully(snbt);
            stripIdentity(data, Double.NaN, Double.NaN, Double.NaN);
            return data;
        } catch (CommandSyntaxException error) {
            throw new IOException("Invalid template entity", error);
        }
    }

    static void stripIdentity(CompoundTag data, double x, double y, double z) throws IOException {
        if (data.getStringOr("id", "").isBlank()) throw new IOException("Missing entity id");
        if (data.contains("Passengers") && data.getList("Passengers").isEmpty()) throw new IOException("Invalid passenger list");
        if (data.contains("block_pos")) captureAnchor(data, x, y, z);
        removeIdentity(data);
        data.remove("Pos");
        for (Tag sub : data.getListOrEmpty("Passengers")) {
            if (!(sub instanceof CompoundTag child)) throw new IOException("Invalid passenger");
            stripIdentity(child, x, y, z);
        }
    }

    private static void removeIdentity(CompoundTag data) {
        data.remove("UUID");
        data.remove("WorldUUIDMost");
        data.remove("WorldUUIDLeast");
        data.remove("Paper.Origin");
        data.remove("Paper.OriginWorld");
    }

    static EntitySnapshot at(TemplateContent.Actor actor, double x, double y, double z, Predicate<EntityType> allowed) {
        try {
            var data = entity(actor.snapshot());
            ListTag angles = new ListTag();
            angles.add(FloatTag.valueOf(actor.yaw()));
            angles.add(FloatTag.valueOf(actor.pitch()));
            data.put("Rotation", angles);
            position(data, x, y, z);
            return place(data, allowed);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static EntitySnapshot place(CompoundTag data, Predicate<EntityType> allowed) {
        for (Tag tag : data.getListOrEmpty("Passengers")) place((CompoundTag) tag, allowed);
        var snapshot = CraftEntitySnapshot.create(data);
        if (snapshot == null || !allowed.test(snapshot.getEntityType())) {
            throw new IllegalArgumentException("Unknown or excluded template entity " + data.getStringOr("id", ""));
        }
        return snapshot;
    }

    // The center of an even-sized painting can lie on a different block from its attachment.
    private static void captureAnchor(CompoundTag data, double x, double y, double z) throws IOException {
        var block = data.getIntArray("block_pos").orElseThrow(IOException::new);
        if (block.length != 3) throw new IOException("Invalid entity attachment");
        if (!"minecraft:painting".equals(data.getStringOr("id", ""))) {
            data.remove("block_pos");
            data.put(ANCHOR, point(0, 0, 0));
            return;
        }
        var pos = data.getListOrEmpty("Pos");
        double dx = block[0] + 0.5 - pos.getDoubleOr(0, x);
        double dy = block[1] + 0.5 - pos.getDoubleOr(1, y);
        double dz = block[2] + 0.5 - pos.getDoubleOr(2, z);
        if (!(dx * dx + dy * dy + dz * dz < 256)) throw new IOException("Invalid entity attachment offset");
        data.remove("block_pos");
        data.put(ANCHOR, point(dx, dy, dz));
    }

    private static ListTag point(double x, double y, double z) {
        var position = new ListTag();
        position.add(DoubleTag.valueOf(x));
        position.add(DoubleTag.valueOf(y));
        position.add(DoubleTag.valueOf(z));
        return position;
    }

    static void position(CompoundTag data, double x, double y, double z) throws IOException {
        data.put("Pos", point(x, y, z));
        if (data.contains(ANCHOR)) {
            var delta = data.getListOrEmpty(ANCHOR);
            data.remove(ANCHOR);
            data.putIntArray("block_pos", new int[]{anchor(x, delta, 0), anchor(y, delta, 1), anchor(z, delta, 2)});
        } else if (needsAttachment(data.getStringOr("id", ""))) {
            data.putIntArray("block_pos", new int[]{(int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)});
        }
        for (Tag child : data.getListOrEmpty("Passengers")) position((CompoundTag) child, x, y, z);
    }

    private static boolean needsAttachment(String type) {
        return switch (type) {
            case "minecraft:painting", "minecraft:item_frame", "minecraft:glow_item_frame" -> true;
            default -> false;
        };
    }

    private static int anchor(double coordinate, ListTag delta, int axis) throws IOException {
        double offset = delta.getDouble(axis).orElseThrow(IOException::new);
        if (!Double.isFinite(offset) || Math.abs(offset) >= 16) throw new IOException("Invalid entity anchor");
        return (int) Math.floor(coordinate + offset);
    }

    static Location spawnLocation(Entity entity, Location target) {
        if (!(entity instanceof CraftEntity craft) || !(craft.getHandle() instanceof BlockAttachedEntity attachment)) {
            return target;
        }
        return attachmentLocation(attachment.getPos(), target);
    }

    static Location attachmentLocation(BlockPos anchor, Location target) {
        // Even paintings can shift their center by half a block along each axis. Reject stale world coordinates.
        if (Math.abs(anchor.getX() + 0.5 - target.getX()) > 0.500001
                || Math.abs(anchor.getY() + 0.5 - target.getY()) > 0.500001
                || Math.abs(anchor.getZ() + 0.5 - target.getZ()) > 0.500001) {
            throw new IllegalArgumentException("Painting attachment outside target block");
        }
        return new Location(target.getWorld(), anchor.getX() + 0.5, anchor.getY() + 0.5, anchor.getZ() + 0.5,
                target.getYaw(), target.getPitch());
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

    private static void rotate(CompoundTag data, Rotation rotation) throws IOException {
        int turns = switch (rotation) {
            case CLOCKWISE_90 -> 1;
            case CLOCKWISE_180 -> 2;
            case COUNTERCLOCKWISE_90 -> -1;
            case NONE -> 0;
        };
        var angle = data.getListOrEmpty("Rotation");
        if (!angle.isEmpty()) angle.set(0, FloatTag.valueOf(angle.getFloatOr(0, 0) + turns * 90));
        if (data.contains(ANCHOR)) rotateAnchor(data, rotation);
        String type = data.getStringOr("id", "");
        if ("minecraft:item_frame".equals(type) || "minecraft:glow_item_frame".equals(type)) {
            var face = Direction.from3DDataValue(data.getIntOr("Facing", 0));
            data.putByte("Facing", (byte) rotation.rotate(face).get3DDataValue());
            if (face.getAxis().isVertical()) {
                int step = (face == Direction.UP ? 2 : -2) * turns;
                data.putByte("ItemRotation", (byte) Math.floorMod(data.getIntOr("ItemRotation", 0) + step, 8));
            }
        } else if ("minecraft:painting".equals(type)) {
            var face = Direction.from2DDataValue(data.getIntOr("facing", 0));
            data.putByte("facing", (byte) rotation.rotate(face).get2DDataValue());
        }
        for (Tag child : data.getListOrEmpty("Passengers")) rotate((CompoundTag) child, rotation);
    }

    private static void rotateAnchor(CompoundTag data, Rotation turn) throws IOException {
        var delta = data.getListOrEmpty(ANCHOR);
        double x = delta.getDouble(0).orElseThrow(IOException::new);
        double y = delta.getDouble(1).orElseThrow(IOException::new);
        double z = delta.getDouble(2).orElseThrow(IOException::new);
        data.put(ANCHOR, switch (turn) {
            case CLOCKWISE_90 -> point(-z, y, x);
            case CLOCKWISE_180 -> point(-x, y, -z);
            case COUNTERCLOCKWISE_90 -> point(z, y, -x);
            case NONE -> delta;
        });
    }

    static Int2ObjectOpenHashMap<byte[]> clearInventories(ChunkTemplate t, Int2ObjectOpenHashMap<byte[]> source,
                                                          BlockFilter filter) {
        var result = source;
        try {
            for (var it = source.int2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var entry = it.next();
                int i = entry.getIntKey(), layer = i / t.sizeX();
                if (!filter.matches(i % t.sizeX(), layer / t.sizeZ(), layer % t.sizeZ())) continue;
                var tag = decode(entry.getValue());
                if (!tag.contains("Items") && !tag.contains("LootTable")) continue;
                tag.remove("Items");
                tag.remove("LootTable");
                tag.remove("LootTableSeed");
                if (result == source) result = source.clone();
                result.put(i, ChunkTemplateImporters.encode(tag));
            }
            return result;
        } catch (IOException ex) {
            throw new UncheckedIOException("Invalid container data", ex);
        }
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

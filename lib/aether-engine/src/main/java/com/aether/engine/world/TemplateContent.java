package com.aether.engine.world;

import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import org.bukkit.Location;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Painting;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.Predicate;

/** Optional template layers. Biome names are stored in the same Y/Z/X order as block states. */
public final class TemplateContent {
    static final TemplateContent EMPTY = new TemplateContent(true, null, List.of());

    /** A root entity and its passengers with coordinates relative to the template's minimum corner. */
    public record Actor(double x, double y, double z, float yaw, float pitch, String snapshot) {
        public Actor {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch) || snapshot.isBlank()) {
                throw new IllegalArgumentException("Invalid template entity");
            }
        }

        /** Removes the original world, position and identity from a Paper entity snapshot. */
        public static Actor fromSnapshot(double x, double y, double z, float yaw, float pitch, String snapshot) {
            try {
                return new Actor(x, y, z, yaw, pitch, TemplateNbt.entity(snapshot).toString());
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }

        /** Resolves the root and its passengers at a destination, rejecting any type outside the caller's policy. */
        public EntitySnapshot at(double x, double y, double z, Predicate<EntityType> allowed) {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                throw new IllegalArgumentException("Non-finite actor destination");
            }
            return TemplateNbt.at(this, x, y, z, allowed);
        }

        private Actor rotate(StructureRotation turn, int sx, int sz) {
            return switch (turn) {
                case CLOCKWISE_90 -> new Actor(invert(z, sz), y, x, yaw + 90, pitch, TemplateNbt.rotate(snapshot, turn));
                case CLOCKWISE_180 -> new Actor(invert(x, sx), y, invert(z, sz), yaw + 180, pitch, TemplateNbt.rotate(snapshot, turn));
                case COUNTERCLOCKWISE_90 -> new Actor(z, y, invert(x, sx), yaw - 90, pitch, TemplateNbt.rotate(snapshot, turn));
                case NONE -> this;
            };
        }

        private static double invert(double offset, int length) {
            return Math.min(length - offset, Math.nextDown((double) length));
        }
    }

    /** Paper omits all hanging-specific data in ordinary snapshots, including displayed items. */
    @RegionThreadOnly
    public static @Nullable EntitySnapshot captureEntity(Entity entity) {
        return entity instanceof Hanging ? TemplateNbt.captureHanging(entity) : entity.createSnapshot();
    }

    /** Paper spawnAt resets a hanging entity's anchor from the supplied position, even after snapshot loading. */
    @RegionThreadOnly
    public static Location spawnLocation(Entity entity, Location target) {
        return entity instanceof Painting ? TemplateNbt.spawnLocation(entity, target) : target;
    }

    private final boolean saveAir;
    private final String @Nullable [] biomes;
    private final List<Actor> entities;

    public TemplateContent(boolean saveAir, String @Nullable [] biomes, List<Actor> entities) {
        this.saveAir = saveAir;
        this.biomes = biomes == null ? null : biomes.clone();
        this.entities = List.copyOf(entities);
        if (entities.size() > 65_536) throw new IllegalArgumentException("Too many template entities");
        if (this.biomes != null) {
            for (String biome : this.biomes) {
                if (biome == null || biome.isBlank()) throw new IllegalArgumentException("Missing biome cell");
            }
        }
    }

    void validate(int sx, int sy, int sz) {
        if (biomes != null && biomes.length != (long) sx * sy * sz) throw new IllegalArgumentException("Invalid biome count");
        for (Actor e : entities) {
            if (e.x < 0 || e.x >= sx || e.y < 0 || e.y >= sy || e.z < 0 || e.z >= sz) {
                throw new IllegalArgumentException("Entity outside template");
            }
        }
    }

    public boolean saveAir() { return saveAir; }
    public boolean hasBiomes() { return biomes != null; }
    public List<Actor> entities() { return entities; }

    public String biome(int index) {
        if (biomes == null) throw new IllegalStateException("Template has no biomes");
        return biomes[index];
    }

    int estimatedBytes(ChunkTemplate template) {
        long total = (biomes == null ? 4L : 8L) * template.volume();
        for (String state : template.rawPalette()) total += 64L + 2L * state.length();
        if (template.rawBlockEntities() != null) {
            for (byte[] tag : template.rawBlockEntities().values()) total += 48L + tag.length;
        }
        for (Actor actor : entities) total += 96L + 2L * actor.snapshot().length();
        return (int) Math.min(total, Integer.MAX_VALUE);
    }

    TemplateContent rotate(StructureRotation turn, int sx, int sz) {
        if (turn == StructureRotation.NONE || biomes == null && entities.isEmpty()) return this;
        String[] next = null;
        if (biomes != null) {
            next = new String[biomes.length];
            for (int i = 0; i < biomes.length; i++) {
                int x = i % sx, z = i / sx % sz;
                int base = i - (z * sx + x);
                int offset = switch (turn) {
                    case CLOCKWISE_90 -> x * sz + sz - z - 1;
                    case CLOCKWISE_180 -> sx * sz - z * sx - x - 1;
                    case COUNTERCLOCKWISE_90 -> (sx - x - 1) * sz + z;
                    case NONE -> throw new AssertionError();
                };
                next[base + offset] = biomes[i];
            }
        }
        return new TemplateContent(saveAir, next, entities.stream().map(e -> e.rotate(turn, sx, sz)).toList());
    }
}

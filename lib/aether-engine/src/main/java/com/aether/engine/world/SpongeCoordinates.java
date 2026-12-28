package com.aether.engine.world;

import net.minecraft.nbt.CompoundTag;
import java.io.IOException;

/** Normalizes Sponge offsets and the distinct absolute-coordinate convention in WorldEdit v2. */
record SpongeCoordinates(Point origin, Point entityBase, Point attachmentBase) {
    private static final Point ZERO = new Point(0, 0, 0);
    static final SpongeCoordinates LOCAL = new SpongeCoordinates(ZERO, ZERO, ZERO);

    record Point(int x, int y, int z) {
        Point negate() { return new Point(-x, -y, -z); }
        Point add(Point delta) { return new Point(x + delta.x, y + delta.y, z + delta.z); }
    }

    static SpongeCoordinates read(CompoundTag root, int version) throws IOException {
        Point top = vector(root, "Offset");
        var meta = root.getCompoundOrEmpty("Metadata");
        var worldEdit = meta.getCompoundOrEmpty("WorldEdit");
        if (version == 2) {
            if (meta.contains("WEOffsetX") || meta.contains("WEOffsetY") || meta.contains("WEOffsetZ")) {
                var relative = checked(meta.getInt("WEOffsetX").orElseThrow(IOException::new),
                        meta.getInt("WEOffsetY").orElseThrow(IOException::new),
                        meta.getInt("WEOffsetZ").orElseThrow(IOException::new));
                return new SpongeCoordinates(relative.negate(), top, top);
            }
            if (worldEdit.contains("Offset")) {
                return new SpongeCoordinates(vector(worldEdit, "Offset").negate(), top, top);
            }
        }
        // In v3 Pos is local, while an unmodified block_pos inside WorldEdit's Data can still be absolute.
        var base = version == 3 && worldEdit.contains("Origin") ? vector(worldEdit, "Origin").add(top) : ZERO;
        return new SpongeCoordinates(top.negate(), ZERO, base);
    }

    private static Point vector(CompoundTag tag, String key) throws IOException {
        if (!tag.contains(key)) return ZERO;
        int[] value = tag.getIntArray(key).orElseThrow(IOException::new);
        if (value.length != 3) throw new IOException("Invalid Sponge " + key);
        return checked(value[0], value[1], value[2]);
    }

    private static Point checked(int x, int y, int z) throws IOException {
        if (Math.abs((long) x) > 30_000_000 || Math.abs((long) y) > 30_000_000 || Math.abs((long) z) > 30_000_000) {
            throw new IOException("Offset outside world bounds");
        }
        return new Point(x, y, z);
    }
}

package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.engine.text.SafeMiniMessage;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/** Lightweight immutable active-island directory entry with cached {@link RegionIdentity}. */
@ThreadSafe
public final class Island {
    /** Inclusive chunk-aligned bounds, common to all dimensions of the active profile. */
    @ThreadSafe
    public record Area(int gridX, int gridZ, int spacing, int sizeChunks, int maxSizeChunks, int baseY) {
        public Area {
            if (sizeChunks < 1 || sizeChunks > maxSizeChunks || maxSizeChunks > spacing || spacing > 8192) {
                throw new IllegalArgumentException("Invalid island bounds");
            }
            long maxCoord = (Integer.MAX_VALUE >>> 4) - (long) spacing;
            if (Math.abs((long) gridX) * spacing > maxCoord || Math.abs((long) gridZ) * spacing > maxCoord) {
                throw new IllegalArgumentException("Island coordinate overflow");
            }
        }

        public int minX() { return minChunkX() << 4; }
        public int minZ() { return minChunkZ() << 4; }
        public int diameter() { return sizeChunks << 4; }
        public int maxX() { return minX() + diameter() - 1; }
        public int maxZ() { return minZ() + diameter() - 1; }
        public int minChunkX() { return gridX * spacing - sizeChunks / 2; }
        public int minChunkZ() { return gridZ * spacing - sizeChunks / 2; }
        public int maxChunkX() { return minChunkX() + sizeChunks - 1; }
        public int maxChunkZ() { return minChunkZ() + sizeChunks - 1; }
        public double centerX() { return minX() + diameter() * 0.5; }
        public double centerZ() { return minZ() + diameter() * 0.5; }
        public int anchorX() { return (gridX * spacing << 4) + 8; }
        public int anchorZ() { return (gridZ * spacing << 4) + 8; }
        public boolean containsChunk(int chunkX, int chunkZ) {
            return Integer.compareUnsigned(chunkX - minChunkX(), sizeChunks) < 0
                    && Integer.compareUnsigned(chunkZ - minChunkZ(), sizeChunks) < 0;
        }
        public boolean contains(int x, int z) {
            return Integer.compareUnsigned(x - minX(), diameter()) < 0
                    && Integer.compareUnsigned(z - minZ(), diameter()) < 0;
        }
        public Area resize(int size) { return new Area(gridX, gridZ, spacing, size, maxSizeChunks, baseY); }
    }

    private final UUID id;
    private final UUID owner;
    private final String rawName, name;
    private final @Nullable Component formatted;
    private final Area area;
    private final String blueprint;
    private final long version;
    private final RegionIdentity region;

    public Island(UUID id, UUID owner, String name, Area area, String blueprint, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.rawName = Objects.requireNonNull(name, "name");
        this.formatted = SafeMiniMessage.isPurePlain(name) ? null : SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, name);
        this.name = formatted == null ? name : SafeMiniMessage.plainText(formatted);
        this.area = Objects.requireNonNull(area, "area");
        this.blueprint = Objects.requireNonNull(blueprint, "blueprint");
        this.version = version;
        this.region = new RegionIdentity("island", id.toString(), owner);
    }

    public UUID id() { return id; }
    public UUID owner() { return owner; }
    public String name() { return name; }
    public String rawName() { return rawName; }
    public Component displayName() { return formatted == null ? Component.text(name) : formatted; }
    public Area area() { return area; }
    public String blueprint() { return blueprint; }
    public long version() { return version; }

    /** Compares island identity without failing on concurrent version or metadata updates. */
    public boolean sameIsland(@Nullable Island other) {
        return other != null && id.equals(other.id);
    }

    public RegionIdentity region() { return region; }

    @Override
    public boolean equals(Object obj) {
        return this == obj || (obj instanceof Island o
                && version == o.version
                && id.equals(o.id) && owner.equals(o.owner)
                && rawName.equals(o.rawName) && area.equals(o.area)
                && blueprint.equals(o.blueprint));
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, owner, rawName, area, blueprint, version);
    }

    @Override
    public String toString() {
        return "Island[id=" + id + ", owner=" + owner + ", name=" + name + ", version=" + version + "]";
    }
}

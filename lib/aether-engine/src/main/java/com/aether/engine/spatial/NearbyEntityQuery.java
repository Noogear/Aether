package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ZeroAlloc;
import com.aether.engine.internal.EngineInternals;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.util.BoundingBox;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Low-allocation spatial entity queries backed directly by Moonrise {@link EntityLookup} and
 * type/class-indexed {@link ChunkEntitySlices} with native {@code maxCount} early cutoffs.
 * Replaces {@code World#getNearbyEntities} (banned by {@code PERF-02}) across suction, combat,
 * minion, pet, and quota hot paths.
 */
@HotPath
@RegionThreadOnly
public final class NearbyEntityQuery {

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private NearbyEntityQuery() {}

    /** O(1) lookup by UUID directly from Moonrise's concurrent entity map without world scanning. */
    public static @Nullable Entity findByUuid(World world, UUID entityId) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(entityId, "entityId");
        net.minecraft.world.entity.Entity found = lookupOf(world).get(entityId);
        return (found == null || found.isRemoved()) ? null : found.getBukkitEntity();
    }

    /** O(1) lookup by numeric entity ID directly from Moonrise's primitive int hash table. */
    public static @Nullable Entity findById(World world, int entityId) {
        Objects.requireNonNull(world, "world");
        net.minecraft.world.entity.Entity found = lookupOf(world).get(entityId);
        return (found == null || found.isRemoved()) ? null : found.getBukkitEntity();
    }

    /**
     * Iterates dropped {@link Item} entities within Euclidean {@code radius} using Moonrise's
     * {@code EntityTypes.ITEM} slice bucket (zero scan of non-item entities). Pass {@code maxCount <= 0}
     * for no limit.
     */
    @ZeroAlloc
    public static int forEachDroppedItem(
            World world, double x, double y, double z, double radius, int maxCount, Consumer<Item> consumer
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(consumer, "consumer");
        requireRadius(radius);
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        boolean fullOwned = RegionClampedEntityScan.isFullBoxOwnedOrThrow(level, box);
        Scratch pool = SCRATCH.get();
        ScratchFrame frame = pool.acquire();
        try {
            frame.predicate.configure(x, y, z, radius * radius, false);
            EntityLookup lookup = lookupOf(level);
            int limit = normalizeLimit(maxCount);
            if (fullOwned) lookup.<ItemEntity>getEntities(EntityTypes.ITEM, box, frame.list, frame.predicate, limit);
            else RegionClampedEntityScan.<ItemEntity>getByType(level, lookup, EntityTypes.ITEM, box, frame.list, frame.predicate, limit);
            int count = frame.list.size();
            for (int i = 0; i < count; i++) consumer.accept((Item) frame.list.get(i).getBukkitEntity());
            return count;
        } finally {
            pool.release(frame);
        }
    }

    /**
     * Iterates alive {@link LivingEntity} instances within Euclidean {@code radius} using Moonrise's
     * class-indexed {@code LivingEntity} slice bucket. Pass {@code maxCount <= 0} for no limit.
     */
    @ZeroAlloc
    public static int forEachLiving(
            World world, double x, double y, double z, double radius, int maxCount, Consumer<LivingEntity> consumer
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(consumer, "consumer");
        requireRadius(radius);
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        boolean fullOwned = RegionClampedEntityScan.isFullBoxOwnedOrThrow(level, box);
        Scratch pool = SCRATCH.get();
        ScratchFrame frame = pool.acquire();
        try {
            frame.predicate.configure(x, y, z, radius * radius, true);
            EntityLookup lookup = lookupOf(level);
            int limit = normalizeLimit(maxCount);
            if (fullOwned) lookup.getEntities(net.minecraft.world.entity.LivingEntity.class, null, box, frame.list, frame.predicate, limit);
            else RegionClampedEntityScan.getByClass(level, lookup, net.minecraft.world.entity.LivingEntity.class, null, box, frame.list, frame.predicate, limit);
            int count = frame.list.size();
            for (int i = 0; i < count; i++) consumer.accept((LivingEntity) frame.list.get(i).getBukkitEntity());
            return count;
        } finally {
            pool.release(frame);
        }
    }

    /**
     * Finds the nearest alive {@link LivingEntity} within Euclidean {@code radius} matching {@code filter}.
     * Evaluates distance on raw NMS entities before wrapping Bukkit handles or running {@code filter}.
     */
    public static @Nullable LivingEntity findNearestLiving(
            World world, double x, double y, double z, double radius, @Nullable Predicate<LivingEntity> filter
    ) {
        Objects.requireNonNull(world, "world");
        requireRadius(radius);
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        boolean fullOwned = RegionClampedEntityScan.isFullBoxOwnedOrThrow(level, box);
        Scratch pool = SCRATCH.get();
        ScratchFrame frame = pool.acquire();
        try {
            frame.predicate.configure(x, y, z, radius * radius, true);
            EntityLookup lookup = lookupOf(level);
            if (fullOwned) lookup.getEntities(net.minecraft.world.entity.LivingEntity.class, null, box, frame.list, frame.predicate, Integer.MAX_VALUE);
            else RegionClampedEntityScan.getByClass(level, lookup, net.minecraft.world.entity.LivingEntity.class, null, box, frame.list, frame.predicate, Integer.MAX_VALUE);
            return pickNearestLiving(frame.list, x, y, z, filter);
        } finally {
            pool.release(frame);
        }
    }

    /** Iterates entities of a specific Bukkit {@link EntityType} within Euclidean {@code radius}. */
    public static int forEachOfType(
            World world, EntityType type, double x, double y, double z,
            double radius, int maxCount, Consumer<Entity> consumer
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(consumer, "consumer");
        requireRadius(radius);
        net.minecraft.world.entity.EntityType<?> nmsType = requireNmsType(type);
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        boolean fullOwned = RegionClampedEntityScan.isFullBoxOwnedOrThrow(level, box);
        Scratch pool = SCRATCH.get();
        ScratchFrame frame = pool.acquire();
        try {
            frame.predicate.configure(x, y, z, radius * radius, false);
            EntityLookup lookup = lookupOf(level);
            int limit = normalizeLimit(maxCount);
            if (fullOwned) lookup.getEntities(nmsType, box, frame.list, frame.predicate, limit);
            else RegionClampedEntityScan.getByType(level, lookup, nmsType, box, frame.list, frame.predicate, limit);
            return dispatchAll(frame.list, consumer);
        } finally {
            pool.release(frame);
        }
    }

    /** Iterates entities overlapping {@code bounds} with an optional Bukkit filter and {@code maxCount} cutoff. */
    public static int forEachInBox(
            World world, BoundingBox bounds, int maxCount,
            @Nullable Predicate<Entity> filter, Consumer<Entity> consumer
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(bounds, "bounds");
        Objects.requireNonNull(consumer, "consumer");
        ServerLevel level = handleOf(world);
        AABB aabb = new AABB(
                bounds.getMinX(), bounds.getMinY(), bounds.getMinZ(),
                bounds.getMaxX(), bounds.getMaxY(), bounds.getMaxZ()
        );
        boolean fullOwned = RegionClampedEntityScan.isFullBoxOwnedOrThrow(level, aabb);
        Scratch pool = SCRATCH.get();
        ScratchFrame frame = pool.acquire();
        try {
            Predicate<net.minecraft.world.entity.Entity> nmsFilter = filter == null
                    ? NOT_REMOVED
                    : e -> !e.isRemoved() && filter.test(e.getBukkitEntity());
            EntityLookup lookup = lookupOf(level);
            int limit = normalizeLimit(maxCount);
            if (fullOwned) lookup.getEntities((net.minecraft.world.entity.Entity) null, aabb, frame.list, nmsFilter, limit);
            else RegionClampedEntityScan.getAll(level, lookup, null, aabb, frame.list, nmsFilter, limit);
            return dispatchAll(frame.list, consumer);
        } finally {
            pool.release(frame);
        }
    }

    /** Counts non-removed entities in a loaded chunk without forcing chunk loads ({@code type == null} = all). */
    public static int countInChunk(World world, int chunkX, int chunkZ, @Nullable EntityType type) {
        Objects.requireNonNull(world, "world");
        ServerLevel level = handleOf(world);
        if (!RegionClampedEntityScan.isChunkOwnedOrThrow(level, chunkX, chunkZ)) return 0;
        ChunkEntitySlices slices = lookupOf(level).getChunk(chunkX, chunkZ);
        if (slices == null || slices.isEmpty()) return 0;
        net.minecraft.world.entity.EntityType<?> nmsType = type == null ? null : requireNmsType(type);
        int minX = (chunkX << 4) - 2, minZ = (chunkZ << 4) - 2;
        AABB chunkBounds = new AABB(minX, level.getMinY() - 64, minZ, minX + 20, level.getMaxY() + 64, minZ + 20);
        Scratch pool = SCRATCH.get();
        ScratchFrame frame = pool.acquire();
        try {
            if (nmsType != null) slices.getEntities(nmsType, chunkBounds, frame.list, NOT_REMOVED, Integer.MAX_VALUE);
            else slices.getEntities((net.minecraft.world.entity.Entity) null, chunkBounds, frame.list, NOT_REMOVED, Integer.MAX_VALUE);
            return frame.list.size();
        } finally {
            pool.release(frame);
        }
    }

    private static @Nullable LivingEntity pickNearestLiving(
            ArrayList<net.minecraft.world.entity.Entity> buf,
            double x, double y, double z, @Nullable Predicate<LivingEntity> filter
    ) {
        LivingEntity best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        for (int i = 0, n = buf.size(); i < n; i++) {
            net.minecraft.world.entity.Entity raw = buf.get(i);
            double d2 = raw.distanceToSqr(x, y, z);
            if (d2 >= bestDistSq) continue;
            LivingEntity candidate = (LivingEntity) raw.getBukkitEntity();
            if (filter != null && !filter.test(candidate)) continue;
            bestDistSq = d2;
            best = candidate;
        }
        return best;
    }

    private static int dispatchAll(ArrayList<net.minecraft.world.entity.Entity> buf, Consumer<Entity> consumer) {
        int count = buf.size();
        for (int i = 0; i < count; i++) consumer.accept(buf.get(i).getBukkitEntity());
        return count;
    }

    private static ServerLevel handleOf(World world) { return ((CraftWorld) world).getHandle(); }
    private static EntityLookup lookupOf(World world) { return lookupOf(handleOf(world)); }
    private static EntityLookup lookupOf(ServerLevel level) { return ((ChunkSystemLevel) level).moonrise$getEntityLookup(); }
    private static AABB sphereBox(double x, double y, double z, double r) { return new AABB(x - r, y - r, z - r, x + r, y + r, z + r); }
    private static int normalizeLimit(int maxCount) { return maxCount <= 0 ? Integer.MAX_VALUE : maxCount; }

    private static void requireRadius(double radius) {
        if (!Double.isFinite(radius) || radius < 0.0D) {
            throw new IllegalArgumentException("radius must be finite and >= 0: " + radius);
        }
    }

    private static net.minecraft.world.entity.EntityType<?> requireNmsType(EntityType type) {
        net.minecraft.world.entity.EntityType<?> nmsType = EngineInternals.nmsEntityType(type);
        if (nmsType == null) throw new IllegalArgumentException("Unmapped entity type: " + type);
        return nmsType;
    }

    private static final Predicate<net.minecraft.world.entity.Entity> NOT_REMOVED = e -> !e.isRemoved();

    private static final class SpherePredicate implements Predicate<net.minecraft.world.entity.Entity> {
        private double x, y, z, radiusSq;
        private boolean requireAlive;
        void configure(double x, double y, double z, double radiusSq, boolean requireAlive) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radiusSq = radiusSq;
            this.requireAlive = requireAlive;
        }
        @Override public boolean test(net.minecraft.world.entity.Entity e) {
            boolean ok = requireAlive ? e.isAlive() : !e.isRemoved();
            return ok && e.distanceToSqr(x, y, z) <= radiusSq;
        }
    }

    private static final class ScratchFrame {
        ArrayList<net.minecraft.world.entity.Entity> list;
        final SpherePredicate predicate = new SpherePredicate();
        ScratchFrame(int cap) { this.list = new ArrayList<>(cap); }
    }

    private static final class Scratch {
        private static final int MAX_RETAINED_CAPACITY = 256;
        private final ScratchFrame primary = new ScratchFrame(32);
        private boolean inUse;

        ScratchFrame acquire() {
            if (inUse) return new ScratchFrame(16);
            inUse = true;
            return primary;
        }

        void release(ScratchFrame used) {
            if (used != primary) return;
            if (primary.list.size() > MAX_RETAINED_CAPACITY) primary.list = new ArrayList<>(32);
            else primary.list.clear();
            inUse = false;
        }
    }
}

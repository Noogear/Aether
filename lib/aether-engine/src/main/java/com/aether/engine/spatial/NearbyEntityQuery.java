package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ZeroAlloc;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.registries.BuiltInRegistries;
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
import java.util.List;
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
        if (radius < 0.0D) return 0;
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        TickThread.ensureTickThread(level, box, "Cannot query nearby entities off region thread");
        Scratch pool = SCRATCH.get();
        ArrayList<net.minecraft.world.entity.Entity> buf = pool.acquire();
        try {
            double rSq = radius * radius;
            lookupOf(level).<ItemEntity>getEntities(
                    EntityTypes.ITEM, box, buf,
                    e -> !e.isRemoved() && e.distanceToSqr(x, y, z) <= rSq, normalizeLimit(maxCount)
            );
            int count = buf.size();
            for (int i = 0; i < count; i++) {
                consumer.accept((Item) buf.get(i).getBukkitEntity());
            }
            return count;
        } finally {
            pool.release(buf);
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
        if (radius < 0.0D) return 0;
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        TickThread.ensureTickThread(level, box, "Cannot query nearby entities off region thread");
        Scratch pool = SCRATCH.get();
        ArrayList<net.minecraft.world.entity.Entity> buf = pool.acquire();
        try {
            double rSq = radius * radius;
            lookupOf(level).getEntities(
                    net.minecraft.world.entity.LivingEntity.class, null, box, buf,
                    e -> e.isAlive() && e.distanceToSqr(x, y, z) <= rSq, normalizeLimit(maxCount)
            );
            int count = buf.size();
            for (int i = 0; i < count; i++) {
                consumer.accept((LivingEntity) buf.get(i).getBukkitEntity());
            }
            return count;
        } finally {
            pool.release(buf);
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
        if (radius < 0.0D) return null;
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        TickThread.ensureTickThread(level, box, "Cannot query nearby entities off region thread");
        Scratch pool = SCRATCH.get();
        ArrayList<net.minecraft.world.entity.Entity> buf = pool.acquire();
        try {
            double rSq = radius * radius;
            lookupOf(level).getEntities(
                    net.minecraft.world.entity.LivingEntity.class, null, box, buf,
                    e -> e.isAlive() && e.distanceToSqr(x, y, z) <= rSq, Integer.MAX_VALUE
            );
            return pickNearestLiving(buf, x, y, z, filter);
        } finally {
            pool.release(buf);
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
        if (radius < 0.0D) return 0;
        net.minecraft.world.entity.EntityType<?> nmsType = resolveNmsType(type);
        if (nmsType == null) return 0;
        ServerLevel level = handleOf(world);
        AABB box = sphereBox(x, y, z, radius);
        TickThread.ensureTickThread(level, box, "Cannot query nearby entities off region thread");
        Scratch pool = SCRATCH.get();
        ArrayList<net.minecraft.world.entity.Entity> buf = pool.acquire();
        try {
            double rSq = radius * radius;
            lookupOf(level).getEntities(
                    nmsType, box, buf,
                    e -> !e.isRemoved() && e.distanceToSqr(x, y, z) <= rSq, normalizeLimit(maxCount)
            );
            return dispatchAll(buf, consumer);
        } finally {
            pool.release(buf);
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
        TickThread.ensureTickThread(level, aabb, "Cannot query nearby entities off region thread");
        Scratch pool = SCRATCH.get();
        ArrayList<net.minecraft.world.entity.Entity> buf = pool.acquire();
        try {
            Predicate<net.minecraft.world.entity.Entity> nmsFilter = filter == null
                    ? e -> !e.isRemoved()
                    : e -> !e.isRemoved() && filter.test(e.getBukkitEntity());
            lookupOf(level).getEntities((net.minecraft.world.entity.Entity) null, aabb, buf, nmsFilter, normalizeLimit(maxCount));
            return dispatchAll(buf, consumer);
        } finally {
            pool.release(buf);
        }
    }

    /** Counts non-removed entities in a loaded chunk without forcing chunk loads ({@code type == null} = all). */
    public static int countInChunk(World world, int chunkX, int chunkZ, @Nullable EntityType type) {
        Objects.requireNonNull(world, "world");
        ServerLevel level = handleOf(world);
        TickThread.ensureTickThread(level, chunkX, chunkZ, "Cannot query chunk entities off region thread");
        ChunkEntitySlices slices = lookupOf(level).getChunk(chunkX, chunkZ);
        if (slices == null || slices.isEmpty()) return 0;
        net.minecraft.world.entity.EntityType<?> nmsType = type == null ? null : resolveNmsType(type);
        if (type != null && nmsType == null) return 0;
        List<net.minecraft.world.entity.Entity> all = slices.getAllEntities();
        int count = 0;
        for (int i = 0, n = all.size(); i < n; i++) {
            net.minecraft.world.entity.Entity entity = all.get(i);
            if (!entity.isRemoved() && (nmsType == null || entity.getType() == nmsType)) count++;
        }
        return count;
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
        for (int i = 0; i < count; i++) {
            consumer.accept(buf.get(i).getBukkitEntity());
        }
        return count;
    }

    private static ServerLevel handleOf(World world) {
        return ((CraftWorld) world).getHandle();
    }

    private static EntityLookup lookupOf(World world) {
        return lookupOf(handleOf(world));
    }

    private static EntityLookup lookupOf(ServerLevel level) {
        return ((ChunkSystemLevel) level).moonrise$getEntityLookup();
    }

    private static AABB sphereBox(double x, double y, double z, double radius) {
        return new AABB(x - radius, y - radius, z - radius, x + radius, y + radius, z + radius);
    }

    private static int normalizeLimit(int maxCount) {
        return maxCount <= 0 ? Integer.MAX_VALUE : maxCount;
    }

    private static net.minecraft.world.entity.@Nullable EntityType<?> resolveNmsType(EntityType bukkitType) {
        return BuiltInRegistries.ENTITY_TYPE.getValue(PaperAdventure.asVanilla(bukkitType.key()));
    }

    private static final class Scratch {
        private static final int MAX_RETAINED_CAPACITY = 256;
        private ArrayList<net.minecraft.world.entity.Entity> list = new ArrayList<>(32);
        private boolean inUse;

        ArrayList<net.minecraft.world.entity.Entity> acquire() {
            if (inUse) return new ArrayList<>(16);
            inUse = true;
            return list;
        }

        void release(ArrayList<net.minecraft.world.entity.Entity> used) {
            if (used != list) return;
            if (list.size() > MAX_RETAINED_CAPACITY) {
                list = new ArrayList<>(32);
            } else {
                list.clear();
            }
            inUse = false;
        }
    }
}

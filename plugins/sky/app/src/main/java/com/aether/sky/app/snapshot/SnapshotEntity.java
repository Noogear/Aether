package com.aether.sky.app.snapshot;

import com.aether.sky.api.IslandSpot;
import com.aether.sky.app.storage.IslandSpotCodec;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** One persistent entity with its passengers and equipment, encoded by Paper. */
record SnapshotEntity(IslandSpot spot, EntitySnapshot data) {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotEntity.class);
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    public static List<SnapshotEntity> capture(Chunk chunk) {
        List<SnapshotEntity> entities = new ArrayList<>();
        for (var entity : chunk.getEntities()) {
            if (!eligible(entity)) continue;
            var vehicle = entity.getVehicle();
            if (vehicle != null && eligible(vehicle)) continue;
            var snapshot = entity.createSnapshot();
            if (snapshot == null) {
                LOG.warn("Skipping non-serializable entity {} in chunk ({}, {})",
                        entity.getType(), chunk.getX(), chunk.getZ());
                continue;
            }
            entities.add(new SnapshotEntity(IslandSpot.at(entity.getLocation()), snapshot));
        }
        if (entities.size() > 65536) throw new IllegalStateException("Too many entities for snapshot column");
        return entities;
    }

    static boolean eligibleType(EntityType type) {
        Class<? extends Entity> cls = type.getEntityClass();
        return cls != null
                && !Player.class.isAssignableFrom(cls)
                && !Item.class.isAssignableFrom(cls)
                && !Projectile.class.isAssignableFrom(cls)
                && !EnderDragon.class.isAssignableFrom(cls);
    }

    private static boolean eligible(Entity entity) {
        return entity.isPersistent() && !(entity instanceof Player || entity instanceof Item
                || entity instanceof Projectile || entity instanceof EnderDragon);
    }

    private static void checkBounds(IslandSpot spot, String world, int x, int z) throws IOException {
        if (!world.equals(spot.world()) || spot.x() < x || spot.x() >= x + 16 || spot.z() < z || spot.z() >= z + 16) {
            throw new IOException("Entity outside snapshot column");
        }
    }

    public void write(DataOutputStream out) throws IOException {
        IslandSpotCodec.writeSpot(out, spot);
        byte[] encoded = data.getAsString().getBytes(StandardCharsets.UTF_8);
        if (encoded.length == 0 || encoded.length > MAX_BYTES) throw new IOException("Entity size exceeds snapshot limit");
        out.writeInt(encoded.length);
        out.write(encoded);
    }

    public static List<SnapshotEntity> read(DataInputStream in, String world, int x, int z) throws IOException {
        if (in.available() == 0) return List.of();
        int count = in.readInt();
        if (count < 0 || count > 65536) throw new IOException("Invalid entity count");
        List<SnapshotEntity> entities = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var spot = IslandSpotCodec.readSpot(in);
            checkBounds(spot, world, x, z);
            int size = in.readInt();
            if (size < 1 || size > MAX_BYTES || size > in.available()) throw new IOException("Invalid entity size");
            String encoded = new String(in.readNBytes(size), StandardCharsets.UTF_8);
            try {
                var snapshot = Bukkit.getEntityFactory().createEntitySnapshot(encoded);
                entities.add(new SnapshotEntity(spot, snapshot));
            } catch (IllegalArgumentException ex) {
                LOG.warn("Skipping corrupt entity snapshot in {} at ({}, {}): {}", world, x, z, ex.getMessage());
            }
        }
        return entities;
    }

    public void spawn(World world, Set<UUID> restoring) {
        Entity entity;
        try {
            entity = data.createEntity(world);
        } catch (RuntimeException ex) {
            LOG.warn("Skipping entity snapshot {} that failed to instantiate in {}", data.getEntityType(), world.getName(), ex);
            return;
        }
        if (!eligible(entity)) {
            LOG.warn("Skipping ineligible entity snapshot {} in world {}", data.getEntityType(), world.getName());
            return;
        }
        List<UUID> ids;
        if (entity.getPassengers().isEmpty()) {
            ids = List.of(entity.getUniqueId());
        } else {
            ArrayList<UUID> collected = new ArrayList<>();
            if (!collect(entity, collected)) {
                LOG.warn("Skipping ineligible entity snapshot {} in world {}", data.getEntityType(), world.getName());
                return;
            }
            ids = collected;
        }
        var target = spot.location(world);
        restoring.addAll(ids);
        try {
            if (!entity.spawnAt(target, CreatureSpawnEvent.SpawnReason.CUSTOM)) {
                LOG.warn("Skipped entity {} whose spawn was cancelled at {}", data.getEntityType(), spot);
            }
        } catch (IllegalArgumentException ex) {
            LOG.warn("Skipped entity {} that threw during spawn at {}", data.getEntityType(), spot, ex);
        } finally {
            for (int i = 0; i < ids.size(); i++) restoring.remove(ids.get(i));
        }
    }

    private static boolean collect(Entity entity, List<UUID> ids) {
        if (!eligible(entity)) return false;
        ids.add(entity.getUniqueId());
        for (Entity passenger : entity.getPassengers()) {
            if (!collect(passenger, ids)) return false;
        }
        return true;
    }
}

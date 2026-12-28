package com.aether.sky.app.snapshot;

import com.aether.engine.world.TemplateContent;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.app.storage.IslandSpotCodec;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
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
public record SnapshotEntity(IslandSpot spot, EntitySnapshot data) {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotEntity.class);
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    public static List<SnapshotEntity> capture(Chunk chunk) {
        List<SnapshotEntity> entities = new ArrayList<>();
        for (var entity : chunk.getEntities()) {
            if (!eligible(entity)) continue;
            var vehicle = entity.getVehicle();
            if (vehicle != null && eligible(vehicle)) continue;
            var snapshot = TemplateContent.captureEntity(entity);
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

    public static boolean eligibleType(EntityType type) {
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
        if (!world.equals(spot.world()) || spot.x() < x || spot.x() >= x + 16L || spot.z() < z || spot.z() >= z + 16L) {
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

    void spawn(World world, Set<UUID> restoring, boolean required) {
        try {
            var target = spot.location(world);
            spawnTree(data.createEntity(world), target, restoring);
        } catch (RuntimeException failure) {
            if (required) throw failure;
            LOG.warn("Skipping entity {} that failed to spawn at {}", data.getEntityType(), spot, failure);
        }
    }

    // Paper's spawnAt adds one entity. Detached passengers returned by createEntity must also enter the world.
    static void spawnTree(Entity root, Location target, Set<UUID> restoring) {
        var tree = new ArrayList<Entity>();
        tree.add(root);
        int reserved = 0;
        try {
            for (int i = 0; i < tree.size(); i++) {
                var entity = tree.get(i);
                if (!eligible(entity) || entity.isValid() || !restoring.add(entity.getUniqueId())) {
                    throw new IllegalStateException("Invalid snapshot entity " + entity.getUniqueId());
                }
                reserved++;
                tree.addAll(entity.getPassengers());
            }
            spawnAll(tree, target);
        } finally {
            for (int i = 0; i < reserved; i++) restoring.remove(tree.get(i).getUniqueId());
        }
    }

    private static void spawnAll(List<Entity> tree, Location base) {
        try {
            for (int i = 0; i < tree.size(); i++) {
                Entity entity = tree.get(i);
                if (i != 0 && entity.isValid()) continue;
                Location target = i == 0 ? base : base.clone();
                if (i != 0) {
                    target.setYaw(entity.getYaw());
                    target.setPitch(entity.getPitch());
                }
                if (!entity.spawnAt(TemplateContent.spawnLocation(entity, target), CreatureSpawnEvent.SpawnReason.CUSTOM)) {
                    throw new IllegalStateException("Cancelled snapshot spawn " + entity.getUniqueId());
                }
            }
        } catch (RuntimeException failure) {
            for (int i = tree.size() - 1; i >= 0; i--) {
                Entity entity = tree.get(i);
                if (entity.isValid()) entity.remove();
            }
            throw failure;
        }
    }
}

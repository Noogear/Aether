package com.aether.sky.app.storage;

import com.aether.sky.api.IslandSpot;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.CreatureSpawnEvent;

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
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    public static List<SnapshotEntity> capture(Chunk chunk) {
        List<SnapshotEntity> entities = new ArrayList<>();
        for (var entity : chunk.getEntities()) {
            if (!eligible(entity)) continue;
            var vehicle = entity.getVehicle();
            if (vehicle != null && eligible(vehicle)) continue;
            var snapshot = entity.createSnapshot();
            if (snapshot == null) throw new IllegalStateException("Cannot capture " + entity.getType());
            entities.add(new SnapshotEntity(IslandSpot.at(entity.getLocation()), snapshot));
        }
        if (entities.size() > 65536) throw new IllegalStateException("Too many entities for snapshot column");
        return entities;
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
        IslandBinary.spot(out, spot);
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
            var spot = IslandBinary.spot(in);
            checkBounds(spot, world, x, z);
            int size = in.readInt();
            if (size < 1 || size > MAX_BYTES || size > in.available()) throw new IOException("Invalid entity size");
            String encoded = new String(in.readNBytes(size), StandardCharsets.UTF_8);
            var snapshot = Bukkit.getEntityFactory().createEntitySnapshot(encoded);
            if (snapshot == null) throw new IOException("Invalid entity data");
            entities.add(new SnapshotEntity(spot, snapshot));
        }
        return entities;
    }

    public void spawn(World world, Set<UUID> restoring) {
        Entity entity = data.createEntity(world);
        var ids = new ArrayList<UUID>();
        collect(entity, ids);
        restoring.addAll(ids);
        try {
            if (!entity.spawnAt(spot.location(world), CreatureSpawnEvent.SpawnReason.CUSTOM)) {
                throw new IllegalStateException("Cannot restore " + data.getEntityType());
            }
        } finally {
            ids.forEach(restoring::remove);
        }
    }

    private static void collect(Entity entity, List<UUID> ids) {
        if (!eligible(entity)) throw new IllegalStateException("Unexpected entity " + entity.getType());
        ids.add(entity.getUniqueId());
        entity.getPassengers().forEach(passenger -> collect(passenger, ids));
    }
}

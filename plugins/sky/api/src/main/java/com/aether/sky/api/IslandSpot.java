package com.aether.sky.api;

import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlRow;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Persistent world key and coordinates of a player-selected island landmark. */
public record IslandSpot(String world, double x, double y, double z, float yaw, float pitch) {
    public static final String COLUMNS = "world_key,pos_x,pos_y,pos_z,yaw,pitch";
    public static final String DDL = "world_key VARCHAR(128) NOT NULL,pos_x DOUBLE PRECISION NOT NULL," +
            "pos_y DOUBLE PRECISION NOT NULL,pos_z DOUBLE PRECISION NOT NULL,yaw DOUBLE PRECISION NOT NULL,pitch DOUBLE PRECISION NOT NULL";

    public static IslandSpot capture(SkyService sky, Island island, Player actor) {
        var p = actor.getLocation();
        if (!island.equals(sky.at(p.getWorld().getUID(), p.getBlockX(), p.getBlockZ()))) throw new SkyProblem("errors.stand");
        return at(p);
    }

    public static IslandSpot at(Location p) {
        p.checkFinite();
        return new IslandSpot(p.getWorld().key().toString(), p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
    }

    public IslandSpot {
        if (world.isBlank() || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !Float.isFinite(pitch)) throw new IllegalArgumentException("Invalid landmark");
    }

    public boolean matches(World target) {
        return world.equals(target.key().toString()) || world.equals(target.getName());
    }

    public Location location(World target) {
        if (!matches(target)) throw new SkyProblem("errors.world");
        return new Location(target, x, y, z, yaw, pitch);
    }

    public Location location(SkyService sky) {
        for (var target : sky.worlds()) {
            if (matches(target)) return location(target);
        }
        throw new SkyProblem("errors.world");
    }

    public static IslandSpot read(SqlRow row, int start) {
        return new IslandSpot(row.getString(start), row.getDouble(start + 1), row.getDouble(start + 2),
                row.getDouble(start + 3), (float) row.getDouble(start + 4), (float) row.getDouble(start + 5));
    }

    public SqlParams bind(SqlParams p, int start) {
        return p.setString(start, world).setDouble(start + 1, x).setDouble(start + 2, y).setDouble(start + 3, z)
                .setDouble(start + 4, yaw).setDouble(start + 5, pitch);
    }
}

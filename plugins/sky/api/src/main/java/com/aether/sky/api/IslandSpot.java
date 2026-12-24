package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Persistent world key and coordinates of a player-selected island landmark. */
@ThreadSafe
public record IslandSpot(String world, double x, double y, double z, float yaw, float pitch) {
    /** Captures {@code actor}'s current position; must run on the player's owning region thread. */
    @RegionThreadOnly
    public static IslandSpot capture(SkyService sky, Island island, Player actor) {
        Location p = actor.getLocation();
        if (p.getWorld() == null || !island.sameIsland(sky.at(p.getWorld().getUID(), p.getBlockX(), p.getBlockZ()))) {
            throw new SkyProblem("errors.stand");
        }
        return at(p);
    }

    public static IslandSpot at(Location p) {
        p.checkFinite();
        World world = p.getWorld();
        if (world == null) throw new IllegalArgumentException("Location missing world");
        return new IslandSpot(world.key().toString(), p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
    }

    public IslandSpot {
        if (world == null || world.isBlank() || world.length() > 128
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            throw new IllegalArgumentException("Invalid landmark");
        }
    }

    public boolean matches(World target) {
        return world.equals(target.key().toString()) || world.equals(target.getName());
    }

    public Location location(World target) {
        if (!matches(target)) throw new SkyProblem("errors.world");
        return new Location(target, x, y, z, yaw, pitch);
    }

    public Location location(SkyService sky) {
        for (World target : sky.worlds()) {
            if (matches(target)) return location(target);
        }
        throw new SkyProblem("errors.world");
    }
}

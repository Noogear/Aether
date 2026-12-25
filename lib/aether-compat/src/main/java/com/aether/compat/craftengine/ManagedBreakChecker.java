package com.aether.compat.craftengine;

import com.aether.gameplay.managedblock.ManagedBlockService;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Package-private seam checking whether a managed block permits player breaking. */
@FunctionalInterface
interface ManagedBreakChecker {

    boolean allowBreak(Player player, Location location);

    static ManagedBreakChecker from(ManagedBlockService managedBlocks) {
        return (player, location) -> {
            World world = location.getWorld();
            return world == null
                    || !managedBlocks.isProtected(world.getUID(), location.getBlockX(), location.getBlockY(), location.getBlockZ())
                    || managedBlocks.canPlayerBreak(player, location.getBlock());
        };
    }
}

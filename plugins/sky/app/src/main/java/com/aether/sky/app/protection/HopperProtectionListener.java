package com.aether.sky.app.protection;

import com.aether.engine.item.InventoryOps;
import com.aether.sky.api.Island;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.jspecify.annotations.Nullable;

/** Optional hopper listener registered only when cross-island hoppers protection is enabled. */
final class HopperProtectionListener implements Listener {
    private final IslandProtection gate;

    HopperProtectionListener(IslandProtection gate) { this.gate = gate; }

    @EventHandler(ignoreCancelled = true)
    public void onInventoryMoveItem(InventoryMoveItemEvent e) {
        var src = e.getSource();
        var dst = e.getDestination();
        HopperState state = new HopperState();
        if (!InventoryOps.forEachPosition(src, state::visitSource)) return;
        if (state.bad) {
            e.setCancelled(true);
            return;
        }
        InventoryOps.forEachPosition(dst, state::visitDest);
        if (state.hasDst && state.bad) e.setCancelled(true);
    }

    private final class HopperState {
        @Nullable World srcWorld;
        @Nullable Island island;
        boolean srcManaged;
        boolean hasDst;
        boolean bad;

        void visitSource(World w, int x, int z) {
            if (bad) return;
            if (srcWorld == null) {
                srcWorld = w;
                srcManaged = gate.worlds.managed(w);
                if (srcManaged) {
                    var entry = gate.active(x, z);
                    island = entry == null ? null : entry.island();
                    if (island == null) bad = true;
                }
            } else if (srcManaged && !insideSource(w, x, z)) {
                bad = true;
            }
        }

        void visitDest(World w, int x, int z) {
            hasDst = true;
            if (bad) return;
            if (!srcManaged) {
                if (gate.worlds.managed(w)) bad = true;
            } else if (!insideSource(w, x, z)) {
                bad = true;
            }
        }

        private boolean insideSource(World w, int x, int z) {
            return w == srcWorld && island != null && island.area().contains(x, z);
        }
    }
}

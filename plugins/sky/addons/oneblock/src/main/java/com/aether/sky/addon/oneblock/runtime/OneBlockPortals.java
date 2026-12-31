package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.OneBlockPlugin;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.storage.OneBlockLedger;
import com.aether.sky.addon.oneblock.storage.OneBlockProgressStore;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.engine.item.Materials;
import com.aether.engine.text.MessageBundle;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.EndPortalFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.Nullable;

import java.util.function.Supplier;

/** Frames are island assets. A fixed socket keeps placement reversible without minting portable frames. */
public final class OneBlockPortals {
    private final SkyService sky;
    private final MessageBundle messages;
    private final Supplier<@Nullable OneBlockProgressStore> database;
    private final OneBlockPlugin plugin;

    public OneBlockPortals(OneBlockPlugin plugin, SkyService sky, MessageBundle messages,
                    Supplier<@Nullable OneBlockProgressStore> database) {
        this.plugin = plugin;
        this.sky = sky;
        this.messages = messages;
        this.database = database;
    }

    public Listener listener() {
        return new PortalListener();
    }

    public static @Nullable BlockFace face(int x, int z) {
        if (Math.abs(x) == 2 && Math.abs(z) <= 1) return x < 0 ? BlockFace.EAST : BlockFace.WEST;
        if (Math.abs(z) == 2 && Math.abs(x) <= 1) return z < 0 ? BlockFace.SOUTH : BlockFace.NORTH;
        return null;
    }

    public static boolean build(Player owner, Role role, Island island, OneBlockLedger.Gate gate, OneBlockPack rules, boolean remove) {
        if (!owner.getUniqueId().equals(island.owner()) || !gate.funded(rules) || gate.open()) return false;
        World world = owner.getWorld();
        int x = island.area().anchorX() + rules.portal.offsetX;
        int z = island.area().anchorZ() + rules.portal.offsetZ;
        int y = island.area().baseY() + 1;
        if (role != Role.OVERWORLD || !Bukkit.isOwnedByCurrentRegion(world, x >> 4, z >> 4)
                || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
        if (!suitable(world, x, y, z, remove)) return false;
        place(world, x, y, z, remove);
        return true;
    }

    private static boolean suitable(World world, int x, int y, int z, boolean remove) {
        for (int i = -2; i <= 2; i++) {
            for (int k = -2; k <= 2; k++) {
                Material material = world.getType(x + i, y, z + k);
                if (remove && face(i, k) != null) {
                    if (material != Material.END_PORTAL_FRAME) return false;
                    EndPortalFrame frame = (EndPortalFrame) world.getBlockData(x + i, y, z + k);
                    if (frame.hasEye()) return false;
                } else if (!Materials.isAir(material)) return false;
            }
        }
        return true;
    }

    private static void place(World world, int x, int y, int z, boolean remove) {
        for (int i = -2; i <= 2; i++) {
            for (int k = -2; k <= 2; k++) {
                BlockFace direction = face(i, k);
                if (direction == null) continue;
                if (remove) world.setType(x + i, y, z + k, Material.AIR);
                else {
                    var frame = (EndPortalFrame) Material.END_PORTAL_FRAME.createBlockData();
                    frame.setFacing(direction);
                    world.setBlockData(x + i, y, z + k, frame);
                }
            }
        }
    }

    private void handlePortal(PlayerPortalEvent event) {
        Location from = event.getFrom();
        if (sky.dimension(from.getWorld()) == null || OneBlockEngine.role(sky, from.getWorld()) != Role.OVERWORLD) return;
        Island island = sky.at(from.getWorld().getUID(), from.getBlockX(), from.getBlockZ());
        if (island == null) return;
        Player player = event.getPlayer();
        OneBlockProgressStore store = database.get();
        if (event.getCause() == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL) {
            if (store != null) recordFirstVisit(store, player, island);
            return;
        }
        if (store != null && passable(store, island, player)) return;
        event.setCancelled(true);
        if (store == null || !store.ledger.gate(island.id(), store.rules(player.getUniqueId())).funded(store.rules(player.getUniqueId())) || !atSocket(from, island, store.rules(player.getUniqueId()))) {
            messages.send(player, "oneblock.sealed");
            return;
        }
        activate(island, player, store);
    }

    private static boolean passable(OneBlockProgressStore store, Island island, Player player) {
        if (store.ledger.gate(island.id(), store.rules(player.getUniqueId())).open()) return true;
        var run = store.find(island.id(), player.getUniqueId());
        return run == null ? !store.rules(player.getUniqueId()).on(OneBlockServices.Kind.GATE) : !run.anchor(Role.END).gateActive();
    }

    private void activate(Island island, Player player, OneBlockProgressStore store) {
        OneBlockRun run = store.acquire(island.id(), player.getUniqueId());
        if (run == null || !sky.members(island.id()).contains(player.getUniqueId())) return;
        sky.exclusive(island, player.getUniqueId(), "", () -> plugin.scheduler().supplyOnEntity(player, () ->
                store.decide(run, new Choice(Action.OPEN, 0, 0, Role.OVERWORLD))).thenCompose(stage -> stage))
                .whenComplete((accepted, error) -> {
                    if (error != null) plugin.getSLF4JLogger().error("End portal activation failed", error);
                    else if (accepted) messages.send(player, "oneblock.open");
                });
    }

    private static boolean atSocket(Location loc, Island island, OneBlockPack rules) {
        int x = island.area().anchorX() + rules.portal.offsetX;
        int z = island.area().anchorZ() + rules.portal.offsetZ;
        int y = island.area().baseY() + 1;
        return Math.abs(loc.getBlockX() - x) <= 1 && Math.abs(loc.getBlockZ() - z) <= 1
                && Math.abs(loc.getBlockY() - y) <= 1 && loc.getWorld().getType(x, y, z) == Material.END_PORTAL;
    }

    private void recordFirstVisit(OneBlockProgressStore store, Player player, Island island) {
        if (!store.rules(player.getUniqueId()).tracks.open(Role.NETHER) || !store.rules(player.getUniqueId()).mechanics.listens(OneBlockRewards.Event.VISIT)) return;
        if (!sky.members(island.id()).contains(player.getUniqueId())) return;
        OneBlockRun run = store.acquire(island.id(), player.getUniqueId());
        if (run == null || run.game.get(OneBlockGame.Stat.PORTAL_BADGE) != 0) return;
        store.decide(run, new Choice(Action.BADGE, 0, 0, Role.NETHER)).whenComplete((ok, error) -> {
            if (error != null) plugin.getSLF4JLogger().warn("OneBlock portal record failed", error);
            else if (ok) messages.send(player, "oneblock.badge");
        });
    }

    private void handleTeleport(PlayerTeleportEvent event) {
        Location to = event.getTo();
        if (sky.dimension(to.getWorld()) == null || OneBlockEngine.role(sky, to.getWorld()) != Role.END) return;
        Island island = sky.at(to.getWorld().getUID(), to.getBlockX(), to.getBlockZ());
        OneBlockProgressStore store = database.get();
        if (island != null && (store == null || !passable(store, island, event.getPlayer()))) {
            event.setCancelled(true);
            messages.send(event.getPlayer(), "oneblock.sealed");
        }
    }

    private final class PortalListener implements Listener {
        @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
        public void onPortal(PlayerPortalEvent event) { handlePortal(event); }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onTeleport(PlayerTeleportEvent event) { handleTeleport(event); }
    }
}

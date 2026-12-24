package com.aether.sky.app;

import com.aether.engine.spatial.SpatialProbe;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.integration.CraftEngineHook;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionProvider;
import com.aether.gameplay.protection.ProviderDecision;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.sky.api.Island;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.data.Openable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.entity.EntityEnterLoveModeEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.PlayerLeashEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryInteractEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerBucketEntityEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerUnleashEntityEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerTakeLecternBookEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.UUID;

final class ProtectionGate implements Listener, ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {
    private final SkyRuntime sky;
    private final CooldownStore cooldowns;

    ProtectionGate(SkyRuntime sky) {
        this.sky = sky;
        cooldowns = sky.plugin.get(CooldownStore.class);
    }

    @Override public String id() { return "aethersky"; }
    @Override public int priority() { return 100; }

    @Override
    public CombatProtectionService.TeamRelation relation(Entity first, Entity second) {
        Island a = sky.member(first.getUniqueId());
        Island b = sky.member(second.getUniqueId());
        return a != null && b != null && a.id().equals(b.id()) ? CombatProtectionService.TeamRelation.SAME_TEAM
                : CombatProtectionService.TeamRelation.NEUTRAL;
    }

    @Override
    public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) {
        var island = sky.at(world.getUID(), x, z);
        return island == null ? null : island.region();
    }

    @Override
    public ProviderDecision evaluate(UUID player, World world, int x, int y, int z, ProtectionAction action) {
        if (!sky.managed(world.getUID())) return ProviderDecision.ABSTAIN;
        var island = active(x, z);
        if (island == null) return ProviderDecision.DENY;
        String key = switch (action) {
            case BREAK -> {
                if (y < world.getMinHeight() || y >= world.getMaxHeight()
                        || !SpatialProbe.areChunksLoaded(world, x >> 4, z >> 4, x >> 4, z >> 4)) yield null;
                yield breakKey(world.getBlockAt(x, y, z).getType());
            }
            case PLACE -> "place";
            case INTERACT -> "interact";
            case OPEN_CONTAINER -> "container";
            case CREATE_SHOP -> "manage";
            case TRADE_SHOP -> "trade";
            case DAMAGE_ENTITY -> "damage_entity";
            case DAMAGE_PLAYER -> "pvp";
        };
        if (key == null) return ProviderDecision.DENY;
        IslandData data = sky.repo.cached(island.id());
        return data != null && sky.flags.allowed(data, player, key) ? ProviderDecision.ALLOW : ProviderDecision.DENY;
    }

    @Nullable Island active(int x, int z) {
        var island = sky.ready() ? sky.repo.directory.at(x, z) : null;
        return island == null || sky.lifecycle.frozen.contains(island.id()) ? null : island;
    }

    boolean allow(Player player, Location pos, String key, boolean mark) {
        return allow(player, pos, key, null, mark);
    }

    private boolean allow(Player player, Location pos, String key, @Nullable String second, boolean mark) {
        var world = pos.getWorld();
        if (!sky.managed(world.getUID())) return true;
        Island island = active(pos.getBlockX(), pos.getBlockZ());
        if (island != null) {
            var data = sky.repo.cached(island.id());
            var denied = data == null ? key : sky.flags.denied(data, player.getUniqueId(), key, second);
            if (denied == null || bypass(player, data, denied)) {
                if (mark) sky.journal.mark(island.id(), world, pos.getBlockX(), pos.getBlockZ());
                return true;
            }
            key = denied;
        }
        return deny(player, island, key);
    }

    boolean physical(String key) {
        String parent = sky.flags.parent(key);
        return switch (parent.isEmpty() ? key : parent) {
            case "build", "interact", "entities", "items" -> true;
            default -> key.equals("pvp");
        };
    }

    boolean bypass(Player player, @Nullable IslandData data, String key) {
        if (sky.flags.environment(key) && (data == null || !sky.flags.rule(data, key))) return false;
        return player.hasPermission("aethersky.bypass");
    }

    private boolean deny(Player player, @Nullable Island island, String key) {
        if (cooldowns.tryAcquire(player.getUniqueId(), "sky.deny", Duration.ofMillis(900))) {
            String role = island == null ? sky.text(player, "outside") : sky.role(island.id(), player.getUniqueId());
            String text = island == null ? sky.text(player, "inside") : sky.text(player, "permission", key);
            player.sendActionBar(Component.text(sky.text(player, "protection", island == null ? role : sky.roleName(player, role), text)));
        }
        return false;
    }

    boolean custom(Player actor, Location pos, CraftEngineHook.Action action) {
        String key = switch (action) {
            case CUSTOM_PLACE, CUSTOM_BREAK, CUSTOM_USE -> "custom";
            case FURNITURE_PLACE, FURNITURE_BREAK, FURNITURE_USE -> "furniture";
        };
        String base = switch (action) {
            case CUSTOM_PLACE, FURNITURE_PLACE -> "place";
            case CUSTOM_BREAK, FURNITURE_BREAK -> "break";
            default -> key;
        };
        return allow(actor, pos, base, base.equals(key) ? null : key, true);
    }

    private void check(Cancellable event, Player player, Block block, String key) {
        if (!allow(player, block.getLocation(), key, true)) event.setCancelled(true);
    }

    static String breakKey(Material type) {
        return switch (type) {
            case SPAWNER, TRIAL_SPAWNER -> "spawner";
            case BEACON -> "beacon";
            case HOPPER -> "hopper";
            default -> "break";
        };
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        var block = event.getBlock();
        check(event, event.getPlayer(), block, breakKey(block.getType()));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (var state : multi.getReplacedBlockStates()) {
                check(event, event.getPlayer(), state.getBlock(), "place");
                if (event.isCancelled()) break;
            }
        } else check(event, event.getPlayer(), event.getBlockPlaced(), "place");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void interact(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null || !sky.managed(block.getWorld().getUID())) return;
        var player = event.getPlayer();
        var action = event.getAction();
        if (action == Action.PHYSICAL) {
            if (block.getType() == Material.FARMLAND && !rule(block.getLocation(), "trample")) event.setCancelled(true);
            else check(event, player, block, block.getType() == Material.FARMLAND ? "farmland" : "button");
            return;
        }
        if (block.getType() == Material.DRAGON_EGG) {
            check(event, player, block, "dragon_egg");
            if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return;
        }
        if (action != Action.RIGHT_CLICK_BLOCK) return;
        rightClick(event, player, block);
    }

    private void rightClick(PlayerInteractEvent event, Player player, Block block) {
        var material = event.getMaterial();
        String key = interaction(block);
        if (material.name().endsWith("_SPAWN_EGG")) {
            if (!egg(player, block, event, key)) event.setCancelled(true);
            return;
        }
        if (material == Material.BUCKET && block.getType() == Material.OBSIDIAN) {
            if (!allow(player, block.getLocation(), "bucket", key, true)) event.setCancelled(true);
            return;
        }
        if (placingAgainst(key, material)) {
            if (!allow(player, block.getLocation(), "interact", false)) event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
            return;
        }
        boolean mutable = !key.equals("container") && (!key.equals("sign") || material != Material.AIR);
        if (!allow(player, block.getLocation(), key, mutable)) event.setCancelled(true);
    }

    private static boolean placingAgainst(String key, Material material) {
        return key.equals("interact") && material.isBlock() && !material.isAir();
    }

    private boolean egg(Player player, Block block, PlayerInteractEvent event, String key) {
        if (!allow(player, block.getLocation(), "egg", key, true)) return false;
        var other = block.getRelative(event.getBlockFace());
        // Island boundaries are chunk aligned. EntitySpawnEvent journals the actual spawn.
        if (other.getX() >> 4 == block.getX() >> 4 && other.getZ() >> 4 == block.getZ() >> 4) return true;
        return allow(player, other.getLocation(), "egg", false);
    }

    private static String interaction(Block block) {
        var type = block.getType();
        if (type.name().endsWith("_SIGN")) return "sign";
        if (type.name().endsWith("_BUTTON") || type == Material.LEVER) return "button";
        if (type == Material.REPEATER || type == Material.COMPARATOR || type == Material.REDSTONE_WIRE) return "redstone";
        if (block.getBlockData() instanceof Openable) return "door";
        if (type == Material.ENDER_CHEST || block.getState(false) instanceof Container) return "container";
        return "interact";
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void fill(PlayerBucketFillEvent e) { check(e, e.getPlayer(), e.getBlock(), "bucket"); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void empty(PlayerBucketEmptyEvent e) { check(e, e.getPlayer(), e.getBlock(), "bucket"); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void book(PlayerTakeLecternBookEvent e) { check(e, e.getPlayer(), e.getLectern().getBlock(), "container"); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void pick(EntityPickupItemEvent e) {
        if (e.getEntity() instanceof Player p && !allow(p, e.getItem().getLocation(), "pickup", false)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent e) {
        if (!allow(e.getPlayer(), e.getItemDrop().getLocation(), "drop", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hang(HangingPlaceEvent e) {
        if (e.getPlayer() != null) check(e, e.getPlayer(), e.getBlock(), "entity_place");
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void entityPlace(EntityPlaceEvent e) {
        if (e.getPlayer() != null) check(e, e.getPlayer(), e.getBlock(), "entity_place");
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hangingBreak(HangingBreakByEntityEvent e) {
        Player player = WorldRules.player(e.getRemover());
        if (player != null && !allow(player, e.getEntity().getLocation(), "entity_break", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void vehicle(VehicleDestroyEvent e) {
        Player player = WorldRules.player(e.getAttacker());
        if (player != null && !allow(player, e.getVehicle().getLocation(), "entity_break", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void armor(PlayerArmorStandManipulateEvent e) {
        if (!allow(e.getPlayer(), e.getRightClicked().getLocation(), "entity_break", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void entity(PlayerInteractEntityEvent e) {
        Entity entity = e.getRightClicked();
        Material material = e.getPlayer().getInventory().getItem(e.getHand()).getType();
        String key = entityKey(material.name(), entity instanceof org.bukkit.entity.AbstractVillager,
                entity instanceof org.bukkit.entity.Vehicle);
        if (!allow(e.getPlayer(), entity.getLocation(), key, true)) e.setCancelled(true);
    }

    static String entityKey(String item, boolean trader, boolean vehicle) {
        if (item.endsWith("_SPAWN_EGG")) return "egg";
        if (item.equals("LEAD")) return "leash";
        if (trader) return "trade";
        return vehicle ? "vehicle" : "interact";
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void leash(PlayerLeashEntityEvent e) {
        if (!allow(e.getPlayer(), e.getEntity().getLocation(), "leash", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void unleash(PlayerUnleashEntityEvent e) {
        if (!allow(e.getPlayer(), e.getEntity().getLocation(), "leash", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void breed(EntityEnterLoveModeEvent e) {
        if (e.getHumanEntity() instanceof Player p && !allow(p, e.getEntity().getLocation(), "breed", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void mount(EntityMountEvent e) {
        if (e.getEntity() instanceof Player p && !allow(p, e.getMount().getLocation(), "vehicle", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void catchEntity(PlayerBucketEntityEvent e) {
        if (!allow(e.getPlayer(), e.getEntity().getLocation(), "bucket", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void fish(PlayerFishEvent e) {
        var p = e.getPlayer();
        var target = e.getCaught();
        var pos = target == null ? e.getHook().getLocation() : target.getLocation();
        if (!allow(p, p.getLocation(), "fish", false) || !allow(p, pos, "fish", target != null)
                || (target instanceof Player && !pvp(p, pos))) e.setCancelled(true);
    }

    boolean pvp(Player player, Location pos) {
        return allow(player, pos, "pvp", false);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void click(InventoryClickEvent e) { inventory(e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void drag(InventoryDragEvent e) { inventory(e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void open(InventoryOpenEvent e) {
        if (e.getPlayer() instanceof Player player) checkInventory(e, player, e.getInventory());
    }

    private void inventory(InventoryInteractEvent e) {
        if (e.getWhoClicked() instanceof Player player) checkInventory(e, player, e.getView().getTopInventory());
    }

    private void checkInventory(Cancellable e, Player player, org.bukkit.inventory.Inventory inventory) {
        var holder = inventory.getHolder(false);
        if (!(holder instanceof Container || holder instanceof org.bukkit.block.DoubleChest
                || holder instanceof Entity && !(holder instanceof Player))) return;
        var pos = inventory.getLocation();
        String key = holder instanceof org.bukkit.entity.AbstractVillager ? "trade" : "container";
        if (pos != null && !allow(player, pos, key, !(e instanceof InventoryOpenEvent))) e.setCancelled(true);
    }

    boolean rule(Location pos, String key) {
        if (!sky.managed(pos.getWorld().getUID())) return true;
        var island = active(pos.getBlockX(), pos.getBlockZ());
        return island != null && rule(island, key);
    }

    boolean rule(Island island, String key) {
        IslandData data = sky.repo.cached(island.id());
        return data != null && sky.flags.rule(data, key);
    }

    boolean mark(Block block) {
        if (!sky.managed(block.getWorld().getUID())) return true;
        var island = active(block.getX(), block.getZ());
        if (island == null) return false;
        sky.journal.mark(island.id(), block.getWorld(), block.getX(), block.getZ());
        return true;
    }
}

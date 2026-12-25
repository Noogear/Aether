package com.aether.sky.app;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.integration.CraftEngineHook;
import com.aether.sky.api.Island;
import net.kyori.adventure.key.Key;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Sign;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.util.NumberConversions;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityEnterLoveModeEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryInteractEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketEntityEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.entity.PlayerLeashEntityEvent;
import org.bukkit.event.player.PlayerTakeLecternBookEvent;
import org.bukkit.event.player.PlayerUnleashEntityEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.inventory.Inventory;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

final class ProtectionGate implements Listener {
    private static final Key DENY_HUD = Key.key("aethersky", "protection_deny");
    private static final Set<Material> SIGNS = buildBySuffix("_SIGN");
    private static final Set<Material> SPAWN_EGGS = buildBySuffix("_SPAWN_EGG");
    private static final Set<Material> OPENABLES = buildOpenables();
    private static final Set<Material> BUTTONS = buildButtons();
    private static final Set<Material> REDSTONE = Collections.unmodifiableSet(EnumSet.of(
            Material.REPEATER, Material.COMPARATOR, Material.REDSTONE_WIRE, Material.DAYLIGHT_DETECTOR));
    private static final Set<Material> CONTAINERS = buildContainers();

    private final SkyRuntime sky;
    private final CooldownStore cooldowns;
    private final HudArbitrator hud;

    ProtectionGate(SkyRuntime sky) {
        this.sky = sky;
        cooldowns = sky.plugin.get(CooldownStore.class);
        hud = sky.plugin.get(HudArbitrator.class);
    }

    private static Set<Material> buildBySuffix(String suffix) {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) if (m.name().endsWith(suffix)) set.add(m);
        return Collections.unmodifiableSet(set);
    }

    private static Set<Material> buildOpenables() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            String n = m.name();
            if (n.endsWith("_DOOR") || n.endsWith("_TRAPDOOR") || n.endsWith("_FENCE_GATE")) set.add(m);
        }
        return Collections.unmodifiableSet(set);
    }

    private static Set<Material> buildButtons() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            if (m.name().endsWith("_BUTTON") || m.name().endsWith("_PRESSURE_PLATE")) set.add(m);
        }
        set.add(Material.LEVER);
        return Collections.unmodifiableSet(set);
    }

    private static Set<Material> buildContainers() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        String[] suffixes = {"SHULKER_BOX", "CHEST", "FURNACE", "BARREL", "HOPPER", "DISPENSER",
                "DROPPER", "SMOKER", "BREWING_STAND", "CRAFTER", "CHISELED_BOOKSHELF",
                "DECORATED_POT", "LECTERN", "JUKEBOX", "CAMPFIRE"};
        for (Material m : Material.values()) {
            String name = m.name();
            for (String s : suffixes) {
                if (name.endsWith(s)) {
                    set.add(m);
                    break;
                }
            }
        }
        return Collections.unmodifiableSet(set);
    }

    @Nullable Island active(int x, int z) {
        if (!sky.ready()) return null;
        var entry = sky.repo.directory.atEntry(x, z);
        return entry == null || entry.frozen ? null : entry.island;
    }

    boolean allow(Player player, Location pos, String key, boolean mark) {
        return allow(player, pos.getWorld(), pos.getBlockX(), pos.getBlockZ(), key, null, mark, true);
    }

    boolean allow(Player player, World world, int x, int z, String key, boolean mark) {
        return allow(player, world, x, z, key, null, mark, true);
    }

    private boolean allow(
            Player player, @Nullable World world, int x, int z,
            String key, @Nullable String second, boolean mark, boolean notify
    ) {
        if (world == null || !sky.skyWorlds.managed(world)) return true;
        var entry = sky.ready() ? sky.repo.directory.atEntry(x, z) : null;
        if (entry == null) return notify && deny(player, null, key);
        if (entry.frozen) return notify && denyFrozen(player);
        var data = (IslandData) entry.hot;
        String denied = checkAllowed(player, data, key, second);
        if (denied == null) {
            if (mark) sky.journal.mark(entry.id, world, x, z);
            return true;
        }
        return notify && deny(player, entry.island, denied);
    }

    private @Nullable String checkAllowed(Player player, @Nullable IslandData data, String key, @Nullable String second) {
        var denied = data == null ? key : sky.flags.denied(data, player.getUniqueId(), key, second);
        return denied == null || bypass(player, data, denied) ? null : denied;
    }

    private boolean denyFrozen(Player player) {
        if (cooldowns.tryAcquire(player.getUniqueId(), "sky.deny", Duration.ofMillis(900))) {
            hud.setActionBar(player.getUniqueId(), DENY_HUD, 60, sky.message(player, "access.frozen"), 1500L);
        }
        return false;
    }

    boolean physical(String key) {
        String parent = sky.flags.parent(key);
        return switch (parent.isEmpty() ? key : parent) {
            case "build", "interact", "entities", "items" -> true;
            default -> "pvp".equals(key);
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
            hud.setActionBar(player.getUniqueId(), DENY_HUD, 60,
                    sky.message(player, "protection", island == null ? role : sky.roleName(player, role), text), 1500L);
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
        return allow(actor, pos.getWorld(), pos.getBlockX(), pos.getBlockZ(), base, base.equals(key) ? null : key, true, true);
    }

    private void check(Cancellable event, Player player, Block block, String key) {
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), key, true)) event.setCancelled(true);
    }

    private boolean allowEntity(Player player, Entity target, String key, boolean mark) {
        return allow(player, target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getZ()), key, mark);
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
    public void breakBlock(BlockBreakEvent event) { check(event, event.getPlayer(), event.getBlock(), breakKey(event.getBlock().getType())); }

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
        if (event.useInteractedBlock() == Event.Result.DENY && event.useItemInHand() == Event.Result.DENY) return;
        Block block = event.getClickedBlock();
        if (block == null || !sky.skyWorlds.managed(block.getWorld())) return;
        var player = event.getPlayer();
        var action = event.getAction();
        Material type = block.getType();
        if (action == Action.PHYSICAL) {
            if (type == Material.FARMLAND || type == Material.TURTLE_EGG) {
                if (!rule(block.getWorld(), block.getX(), block.getZ(), sky.flags.trampleFlag)) event.setCancelled(true);
                else check(event, player, block, "farmland");
            } else check(event, player, block, "button");
            return;
        }
        if (type == Material.DRAGON_EGG) {
            check(event, player, block, "dragon_egg");
            if (event.useInteractedBlock() == Event.Result.DENY) return;
        }
        if (action == Action.RIGHT_CLICK_BLOCK) rightClick(event, player, block, type);
    }

    private void rightClick(PlayerInteractEvent event, Player player, Block block, Material type) {
        var material = event.getMaterial();
        String key = interaction(type);
        if (handleSpecialRightClick(event, player, block, type, material, key)) return;
        boolean mutable = !"container".equals(key) && (!"sign".equals(key) || material != Material.AIR);
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), key, mutable)) event.setCancelled(true);
    }

    private boolean handleSpecialRightClick(
            PlayerInteractEvent event, Player player, Block block, Material type, Material material, String key
    ) {
        if (SPAWN_EGGS.contains(material)) {
            if (!egg(player, block, event)) event.setCancelled(true);
            return true;
        }
        if (material == Material.BUCKET && type == Material.OBSIDIAN) {
            if (!allow(player, block.getWorld(), block.getX(), block.getZ(), "bucket", true)) event.setCancelled(true);
            return true;
        }
        if ("sign".equals(key) && isBoundSign(block)) return true;
        if ("interact".equals(key) && material.isBlock() && !isAir(material)) {
            if (!allow(player, block.getWorld(), block.getX(), block.getZ(), "interact", null, false, false)) {
                event.setUseInteractedBlock(Event.Result.DENY);
            }
            return true;
        }
        return false;
    }

    private static boolean isAir(Material m) {
        return m == Material.AIR || m == Material.CAVE_AIR || m == Material.VOID_AIR;
    }

    private static boolean isBoundSign(Block block) {
        return block.getState(false) instanceof Sign sign && sign.isWaxed()
                && !sign.getPersistentDataContainer().isEmpty();
    }

    private boolean egg(Player player, Block block, PlayerInteractEvent event) {
        World w = block.getWorld();
        int bx = block.getX(), bz = block.getZ();
        if (!allow(player, w, bx, bz, "egg", true)) return false;
        int ox = bx + event.getBlockFace().getModX(), oz = bz + event.getBlockFace().getModZ();
        if (ox >> 4 == bx >> 4 && oz >> 4 == bz >> 4) return true;
        return allow(player, w, ox, oz, "egg", false);
    }

    @SuppressWarnings("deprecation")
    private static String interaction(Material type) {
        if (!type.isInteractable()) return "interact";
        if (SIGNS.contains(type)) return "sign";
        if (BUTTONS.contains(type)) return "button";
        if (REDSTONE.contains(type)) return "redstone";
        if (CONTAINERS.contains(type)) return "container";
        if (OPENABLES.contains(type)) return "door";
        return "interact";
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void fill(PlayerBucketFillEvent e) { check(e, e.getPlayer(), e.getBlock(), "bucket"); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void empty(PlayerBucketEmptyEvent e) { check(e, e.getPlayer(), e.getBlock(), "bucket"); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void book(PlayerTakeLecternBookEvent e) { check(e, e.getPlayer(), e.getLectern().getBlock(), "container"); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void drop(PlayerDropItemEvent e) { if (!allowEntity(e.getPlayer(), e.getItemDrop(), "drop", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void pick(EntityPickupItemEvent e) { if (e.getEntity() instanceof Player p && !allowEntity(p, e.getItem(), "pickup", false)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hang(HangingPlaceEvent e) {
        Player p = e.getPlayer();
        if (p == null) return;
        Block b = e.getBlock();
        var f = e.getBlockFace();
        if (!allow(p, b.getWorld(), b.getX() + f.getModX(), b.getZ() + f.getModZ(), "entity_place", true)) {
            e.setCancelled(true);
        }
    }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void entityPlace(EntityPlaceEvent e) { if (e.getPlayer() != null && !allowEntity(e.getPlayer(), e.getEntity(), "entity_place", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hangingBreak(HangingBreakByEntityEvent e) {
        Player p = WorldRules.player(e.getRemover());
        if (p != null && !allowEntity(p, e.getEntity(), "entity_break", true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void vehicle(VehicleDestroyEvent e) {
        Player p = WorldRules.player(e.getAttacker());
        if (p != null && !allowEntity(p, e.getVehicle(), "entity_break", true)) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void armor(PlayerArmorStandManipulateEvent e) { if (!allowEntity(e.getPlayer(), e.getRightClicked(), "entity_break", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void leash(PlayerLeashEntityEvent e) { if (!allowEntity(e.getPlayer(), e.getEntity(), "leash", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void unleash(PlayerUnleashEntityEvent e) { if (!allowEntity(e.getPlayer(), e.getEntity(), "leash", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void breed(EntityEnterLoveModeEvent e) { if (e.getHumanEntity() instanceof Player p && !allowEntity(p, e.getEntity(), "breed", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void mount(EntityMountEvent e) { if (e.getEntity() instanceof Player p && !allowEntity(p, e.getMount(), "vehicle", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void catchEntity(PlayerBucketEntityEvent e) { if (!allowEntity(e.getPlayer(), e.getEntity(), "bucket", true)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void click(InventoryClickEvent e) { inventory(e); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void drag(InventoryDragEvent e) { inventory(e); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void open(InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p) checkInventory(e, p, e.getInventory()); }

    static String entityKey(Material item, boolean villager, boolean vehicle) {
        if (SPAWN_EGGS.contains(item)) return "egg";
        if (item == Material.LEAD) return "leash";
        if (villager) return "trade";
        return vehicle ? "vehicle" : "interact";
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void entity(PlayerInteractEntityEvent e) {
        Entity target = e.getRightClicked();
        Material item = e.getPlayer().getInventory().getItem(e.getHand()).getType();
        String key = entityKey(item, target instanceof AbstractVillager, target instanceof Vehicle);
        if (!allowEntity(e.getPlayer(), target, key, true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void fish(PlayerFishEvent e) {
        Player p = e.getPlayer();
        Entity caught = e.getCaught();
        Entity target = caught == null ? e.getHook() : caught;
        if (!allowEntity(p, p, "fish", false) || !allowEntity(p, target, "fish", caught != null)
                || (caught instanceof Player && !pvp(p, target))) e.setCancelled(true);
    }

    boolean pvp(Player player, Entity target) { return allowEntity(player, target, "pvp", false); }

    private void inventory(InventoryInteractEvent e) {
        if (e.getWhoClicked() instanceof Player player) checkInventory(e, player, e.getView().getTopInventory());
    }

    private void checkInventory(Cancellable e, Player player, Inventory inventory) {
        var holder = inventory.getHolder(false);
        if (!(holder instanceof Container || holder instanceof DoubleChest || holder instanceof Entity && !(holder instanceof Player))) return;
        String key = holder instanceof AbstractVillager ? "trade" : "container";
        boolean mark = !(e instanceof InventoryOpenEvent);
        InventoryOps.forEachPosition(inventory, (world, x, z) -> {
            if (!e.isCancelled() && !allow(player, world, x, z, key, mark)) e.setCancelled(true);
        });
    }

    boolean rule(World world, int x, int z, IslandPermissions.@Nullable Flag flag) {
        if (!sky.skyWorlds.managed(world)) return true;
        Island island = active(x, z);
        return island != null && rule(island, flag);
    }

    boolean rule(Island island, IslandPermissions.@Nullable Flag flag) {
        IslandData data = sky.repo.cached(island.id());
        return data != null && sky.flags.rule(data, flag);
    }

    boolean mark(Block block) {
        World w = block.getWorld();
        if (!sky.skyWorlds.managed(w)) return true;
        Island island = active(block.getX(), block.getZ());
        if (island == null) return false;
        sky.journal.mark(island.id(), w, block.getX(), block.getZ());
        return true;
    }
}

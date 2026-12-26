package com.aether.sky.app;

import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.common.CooldownStore;
import com.aether.sky.api.Island;
import com.aether.sky.app.policy.ProtectionRuleConfig.FlagPair;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Sign;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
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
import org.bukkit.event.entity.PlayerLeashEntityEvent;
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
import org.bukkit.event.player.PlayerTakeLecternBookEvent;
import org.bukkit.event.player.PlayerUnleashEntityEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

final class ProtectionGate implements Listener {
    private static final Key DENY_HUD = Key.key("aethersky", "protection_deny");

    private final SkyRuntime sky;
    private final CooldownStore cooldowns;
    private final HudArbitrator hud;
    final BlockRegistry blocks;
    final ItemRegistry items;

    ProtectionGate(SkyRuntime sky) {
        this.sky = sky;
        cooldowns = sky.plugin.get(CooldownStore.class);
        hud = sky.plugin.get(HudArbitrator.class);
        blocks = sky.plugin.get(BlockRegistry.class);
        items = sky.plugin.get(ItemRegistry.class);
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

    boolean allow(Player player, World world, int x, int z, FlagPair pair, boolean mark) {
        return allow(player, world, x, z, pair.primary(), pair.secondary(), mark, true);
    }

    private boolean allow(
            Player player, @Nullable World world, int x, int z,
            String key, @Nullable String second, boolean mark, boolean notify
    ) {
        String worldKey = sky.skyWorlds.canonicalKey(world);
        if (worldKey == null) return true;
        var entry = sky.ready() ? sky.repo.directory.atEntry(x, z) : null;
        if (entry == null) return notify && deny(player, null, key);
        if (entry.frozen) return notify && denyFrozen(player);
        var data = (IslandData) entry.hot;
        String denied = checkAllowed(player, data, worldKey, key, second);
        if (denied == null) {
            if (mark) sky.storage().journal().mark(entry.id, world, x, z);
            return true;
        }
        return notify && deny(player, entry.island, denied);
    }

    private @Nullable String checkAllowed(
            Player player, @Nullable IslandData data, String worldKey, String key, @Nullable String second
    ) {
        var denied = data == null ? key : sky.flags.denied(data, worldKey, player.getUniqueId(), key, second);
        return denied == null || bypass(player, data, worldKey, denied) ? null : denied;
    }

    private boolean denyFrozen(Player player) {
        if (cooldowns.tryAcquire(player.getUniqueId(), "sky.deny", Duration.ofMillis(900))) {
            hud.setActionBar(player.getUniqueId(), DENY_HUD, 60, sky.message("access.frozen"), 1500L);
        }
        return false;
    }

    boolean bypass(Player player, @Nullable IslandData data, String worldKey, String key) {
        if (sky.flags.environment(key) && (data == null || !sky.flags.rule(data, worldKey, sky.flags.flag(key)))) return false;
        return sky.presence.bypass(player);
    }

    private boolean deny(Player player, @Nullable Island island, String key) {
        if (cooldowns.tryAcquire(player.getUniqueId(), "sky.deny", Duration.ofMillis(900))) {
            hud.setActionBar(player.getUniqueId(), DENY_HUD, 60, denial(player, island, key), 1500L);
        }
        return false;
    }

    Component denial(Player viewer, @Nullable Island island, String key) {
        if (island == null) {
            return sky.message("protection", sky.message("outside"), sky.message("inside"));
        }
        String role = sky.labels.roleName(viewer, sky.role(island.id(), viewer.getUniqueId()));
        return sky.message("protection", role, sky.message("permission", sky.labels.flagLabel(viewer, key)));
    }

    private void check(Cancellable event, Player player, Block block, String key) {
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), key, true)) event.setCancelled(true);
    }

    private void check(Cancellable event, Player player, Block block, FlagPair pair) {
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), pair, true)) event.setCancelled(true);
    }

    private boolean allowEntity(Player player, Entity target, String key, boolean mark) {
        return allow(player, target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getZ()), key, mark);
    }

    private boolean allowEntity(Player player, Entity target, FlagPair pair, boolean mark) {
        return allow(player, target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getZ()), pair, mark);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        Block block = event.getBlock();
        check(event, event.getPlayer(), block, sky.flags.classifier().classifyBreak(block, blocks));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        String customId = sky.flags.classifier().hasCustomBlockRules() ? items.identify(event.getItemInHand()) : null;
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (var state : multi.getReplacedBlockStates()) {
                Block block = state.getBlock();
                check(event, event.getPlayer(), block, sky.flags.classifier().classifyPlace(block.getType(), customId));
                if (event.isCancelled()) break;
            }
        } else {
            Block placed = event.getBlockPlaced();
            check(event, event.getPlayer(), placed, sky.flags.classifier().classifyPlace(placed.getType(), customId));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void interact(PlayerInteractEvent event) {
        if (event.useInteractedBlock() == Event.Result.DENY && event.useItemInHand() == Event.Result.DENY) return;
        Player player = event.getPlayer();
        Action action = event.getAction();
        Block block = event.getClickedBlock();
        if (block == null) {
            if (action == Action.RIGHT_CLICK_AIR) rightClickAir(event, player);
            return;
        }
        if (!sky.skyWorlds.managed(block.getWorld())) return;
        Material type = block.getType();
        if (action == Action.PHYSICAL) {
            handlePhysical(event, player, block);
            return;
        }
        if (type == Material.DRAGON_EGG) {
            check(event, player, block, sky.flags.classifier().classifyInteractBlock(block, blocks));
            if (event.useInteractedBlock() == Event.Result.DENY) return;
        }
        if (action == Action.RIGHT_CLICK_BLOCK) rightClick(event, player, block, type);
    }

    private void rightClickAir(PlayerInteractEvent event, Player player) {
        World world = player.getWorld();
        if (!sky.skyWorlds.managed(world)) return;
        FlagPair itemPair = sky.flags.classifier().classifyUseItem(event.getItem(), event.getMaterial(), items);
        if (itemPair == null) return;
        Location loc = player.getLocation();
        if (!allow(player, world, loc.getBlockX(), loc.getBlockZ(), itemPair, false)) {
            event.setUseItemInHand(Event.Result.DENY);
        }
    }

    private void handlePhysical(PlayerInteractEvent event, Player player, Block block) {
        var physical = sky.flags.classifier().classifyPhysical(block, blocks);
        String envRule = physical.rule();
        if (envRule != null && !rule(block.getWorld(), block.getX(), block.getZ(), sky.flags.flag(envRule))) {
            event.setCancelled(true);
            return;
        }
        check(event, player, block, physical);
    }

    private void rightClick(PlayerInteractEvent event, Player player, Block block, Material type) {
        Material material = event.getMaterial();
        FlagPair pair = sky.flags.classifier().classifyInteractBlock(block, blocks);
        if (handleSpecialRightClick(event, player, block, type, material, pair)) return;
        String key = pair.primary();
        boolean mutable = !"container".equals(key) && (!"sign".equals(key) || material != Material.AIR);
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), pair, mutable)) event.setCancelled(true);
    }

    private boolean handleSpecialRightClick(
            PlayerInteractEvent event, Player player, Block block, Material type, Material material, FlagPair blockPair
    ) {
        FlagPair itemPair = sky.flags.classifier().classifyUseItem(event.getItem(), material, items);
        if (itemPair != null) {
            boolean ok = "egg".equals(itemPair.primary())
                    ? egg(player, block, event, itemPair)
                    : allow(player, block.getWorld(), block.getX(), block.getZ(), itemPair, true);
            if (!ok) {
                event.setCancelled(true);
                return true;
            }
            if (player.isSneaking() || ("interact".equals(blockPair.primary()) && blockPair.secondary() == null)) {
                return true;
            }
        }
        if (material == Material.BUCKET && type == Material.OBSIDIAN) {
            if (!allow(player, block.getWorld(), block.getX(), block.getZ(), "bucket", true)) event.setCancelled(true);
            return true;
        }
        if ("sign".equals(blockPair.primary()) && isBoundSign(block)) return true;
        return suppressPlainBlockInteract(event, player, block, material, blockPair);
    }

    private boolean suppressPlainBlockInteract(
            PlayerInteractEvent event, Player player, Block block, Material material, FlagPair blockPair
    ) {
        if (!"interact".equals(blockPair.primary()) || blockPair.secondary() != null || !material.isBlock() || isAir(material)) {
            return false;
        }
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), "interact", null, false, false)) {
            event.setUseInteractedBlock(Event.Result.DENY);
        }
        return true;
    }

    private static boolean isAir(Material m) {
        return m == Material.AIR || m == Material.CAVE_AIR || m == Material.VOID_AIR;
    }

    private static boolean isBoundSign(Block block) {
        return block.getState(false) instanceof Sign sign && sign.isWaxed()
                && !sign.getPersistentDataContainer().isEmpty();
    }

    private boolean egg(Player player, Block block, PlayerInteractEvent event, FlagPair pair) {
        World w = block.getWorld();
        int bx = block.getX(), bz = block.getZ();
        if (!allow(player, w, bx, bz, pair, true)) return false;
        int ox = bx + event.getBlockFace().getModX(), oz = bz + event.getBlockFace().getModZ();
        if (ox >> 4 == bx >> 4 && oz >> 4 == bz >> 4) return true;
        return allow(player, w, ox, oz, pair, false);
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

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void entity(PlayerInteractEntityEvent e) {
        Entity target = e.getRightClicked();
        ItemStack stack = e.getPlayer().getInventory().getItem(e.getHand());
        FlagPair pair = sky.flags.classifier().classifyInteractEntity(target, stack, stack.getType(), items);
        if (!allowEntity(e.getPlayer(), target, pair, true)) e.setCancelled(true);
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
        FlagPair pair = sky.flags.classifier().classifyContainer(holder);
        boolean mark = !(e instanceof InventoryOpenEvent);
        InventoryOps.forEachPosition(inventory, (world, x, z) -> {
            if (!e.isCancelled() && !allow(player, world, x, z, pair, mark)) e.setCancelled(true);
        });
    }

    boolean rule(World world, int x, int z, IslandPermissions.@Nullable Flag flag) {
        if (!sky.skyWorlds.managed(world)) return true;
        Island island = active(x, z);
        return island != null && rule(world, island, flag);
    }

    boolean rule(World world, Island island, IslandPermissions.@Nullable Flag flag) {
        String worldKey = sky.skyWorlds.canonicalKey(world);
        if (worldKey == null) return false;
        IslandData data = sky.repo.cached(island.id());
        return data != null && sky.flags.rule(data, worldKey, flag);
    }

    boolean mark(Block block) {
        World w = block.getWorld();
        if (!sky.skyWorlds.managed(w)) return true;
        Island island = active(block.getX(), block.getZ());
        if (island == null) return false;
        sky.storage().journal().mark(island.id(), w, block.getX(), block.getZ());
        return true;
    }
}

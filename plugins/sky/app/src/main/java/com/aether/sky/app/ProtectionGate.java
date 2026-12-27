package com.aether.sky.app;

import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.common.CooldownStore;
import com.aether.sky.app.ActionTargetClassifier.Key;
import com.aether.sky.app.ActionTargetClassifier.Match;
import com.aether.sky.app.IslandGridDirectory.Entry;
import com.aether.sky.app.IslandPermissions.Flag;
import net.kyori.adventure.text.Component;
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
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

final class ProtectionGate implements Listener {
    private static final net.kyori.adventure.key.Key DENY_HUD = net.kyori.adventure.key.Key.key("aethersky", "protection_deny");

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

    @Nullable Entry entry(int x, int z) {
        return sky.ready() ? sky.repo.directory.atEntry(x, z) : null;
    }

    @Nullable Entry active(int x, int z) {
        var e = entry(x, z);
        return e == null || e.frozen() ? null : e;
    }

    boolean allow(Player player, World world, int x, int z, Key action) {
        String key = sky.skyWorlds.canonicalKey(world);
        if (key == null) return true;
        var entry = entry(x, z);
        if (entry == null) return deny(player, null, null);
        var policy = sky.flags.policy(key);
        return allow(player, key, policy, entry, policy.classifier().fixed(action), true);
    }

    boolean allow(Player player, String key, IslandPolicy policy, @Nullable Entry entry, Match match, boolean notify) {
        if (entry == null || entry.frozen()) return notify && deny(player, entry, null);
        IslandData data = sky.repo.cached(entry);
        var access = data == null ? null : data.world(key);
        if (match.rule() != null && (data == null || !policy.rule(access, match.rule()))) return false;
        return check(player, policy, entry, access, match, notify);
    }

    boolean check(Player player, IslandPolicy policy, Entry entry, IslandData.@Nullable WorldAccess access,
                  Match match, boolean notify) {
        var data = entry.hot;
        Flag denied = data == null ? match.primary()
                : policy.denied(data, access, player.getUniqueId(), match.primary(), match.secondary());
        if (denied == null || bypass(player, data, access, policy, denied)) return true;
        return notify && deny(player, entry, denied);
    }

    boolean bypass(Player player, @Nullable IslandData data, IslandData.@Nullable WorldAccess access,
                   IslandPolicy policy, Flag denied) {
        if (denied.rule() && (data == null || !policy.rule(access, denied))) return false;
        return sky.presence.bypass(player);
    }

    boolean deny(Player player, @Nullable Entry entry, @Nullable Flag flag) {
        if (cooldowns.tryAcquire(player.getUniqueId(), "sky.deny", Duration.ofMillis(900))) {
            hud.setActionBar(player.getUniqueId(), DENY_HUD, 60, denial(player, entry, flag), 1500L);
        }
        return false;
    }

    Component denial(Player viewer, @Nullable Entry entry, @Nullable Flag flag) {
        if (entry == null) return sky.message("protection", sky.message("outside"), sky.message("inside"));
        if (entry.frozen()) return sky.message("access.frozen");
        if (entry.hot == null) return sky.message("loading");
        String role = sky.labels.roleName(viewer, entry.hot.role(viewer.getUniqueId()));
        String key = java.util.Objects.requireNonNull(flag).key();
        return sky.message("protection", role, sky.message("permission", sky.labels.flagLabel(viewer, key)));
    }

    private void check(Cancellable event, Player player, Block block, Key action) {
        if (!allow(player, block.getWorld(), block.getX(), block.getZ(), action)) event.setCancelled(true);
    }

    private boolean allowEntity(Player player, Entity target, Key action) {
        return allow(player, target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getZ()), action);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        Block block = event.getBlock();
        String key = sky.skyWorlds.canonicalKey(block.getWorld());
        if (key == null) return;
        var entry = entry(block.getX(), block.getZ());
        if (entry == null || entry.frozen()) {
            event.setCancelled(true);
            deny(event.getPlayer(), entry, null);
            return;
        }
        var policy = sky.flags.policy(key);
        var c = policy.classifier();
        var pair = c.classifyBreak(block.getType(), c.customBreak() ? blocks.identify(block) : null);
        if (!allow(event.getPlayer(), key, policy, entry, pair, true)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        World world = placed.getWorld();
        String key = sky.skyWorlds.canonicalKey(world);
        if (key == null) return;
        if (!sky.ready()) {
            event.setCancelled(true);
            return;
        }
        var policy = sky.flags.policy(key);
        String id = policy.classifier().customPlace() ? items.identify(event.getItemInHand()) : null;
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (var state : multi.getReplacedBlockStates()) {
                // A multi-place describes one placement in the source world.
                if (state.getWorld() != world || !place(event.getPlayer(), state.getBlock(), key, policy, id)) {
                    event.setCancelled(true);
                    return;
                }
            }
        } else if (!place(event.getPlayer(), placed, key, policy, id)) event.setCancelled(true);
    }

    private boolean place(Player player, Block block, String key, IslandPolicy policy, @Nullable String id) {
        var pair = policy.classifier().classifyPlace(block.getType(), id);
        return allow(player, key, policy, entry(block.getX(), block.getZ()), pair, true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void interact(PlayerInteractEvent event) {
        if (event.useInteractedBlock() == Event.Result.DENY && event.useItemInHand() == Event.Result.DENY) return;
        Block block = event.getClickedBlock();
        if (block == null) {
            if (event.getAction() == Action.RIGHT_CLICK_AIR) rightClickAir(event);
            return;
        }
        String key = sky.skyWorlds.canonicalKey(block.getWorld());
        if (key == null) return;
        Material type = block.getType();
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK && event.getAction() != Action.PHYSICAL
                && type != Material.DRAGON_EGG) return;
        if (!sky.ready()) {
            event.setCancelled(true);
            return;
        }
        interactBlock(event, block, type, key, sky.flags.policy(key));
    }

    private void interactBlock(PlayerInteractEvent event, Block block, Material type, String key, IslandPolicy policy) {
        var entry = sky.repo.directory.atEntry(block.getX(), block.getZ());
        var c = policy.classifier();
        if (event.getAction() == Action.PHYSICAL) {
            var pair = c.classifyPhysical(type, c.customPhysical() ? blocks.identify(block) : null);
            if (!allow(event.getPlayer(), key, policy, entry, pair, true)) event.setCancelled(true);
            return;
        }
        var pair = c.classifyInteractBlock(type, c.customInteract() ? blocks.identify(block) : null);
        if (type == Material.DRAGON_EGG) {
            if (!allow(event.getPlayer(), key, policy, entry, pair, true)) event.setCancelled(true);
            if (event.useInteractedBlock() == Event.Result.DENY) return;
        }
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK) rightClick(event, block, type, key, policy, entry, pair);
    }

    private void rightClickAir(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        String key = sky.skyWorlds.canonicalKey(player.getWorld());
        if (key == null) return;
        if (!sky.ready()) {
            event.setUseItemInHand(Event.Result.DENY);
            return;
        }
        var policy = sky.flags.policy(key);
        var pair = policy.classifier().classifyUseItem(event.getItem(), event.getMaterial(), items);
        if (pair == null) return;
        var entry = entry(NumberConversions.floor(player.getX()), NumberConversions.floor(player.getZ()));
        if (!allow(player, key, policy, entry, pair, true)) event.setUseItemInHand(Event.Result.DENY);
    }

    private void rightClick(PlayerInteractEvent event, Block block, Material type, String key, IslandPolicy policy,
                            @Nullable Entry entry, Match blockPair) {
        Player player = event.getPlayer();
        Material material = event.getMaterial();
        boolean plain = blockPair.primary() == policy.classifier().fixed(Key.INTERACT).primary() && blockPair.secondary() == null;
        var itemPair = policy.classifier().classifyUseItem(event.getItem(), material, items);
        if (itemPair != null) {
            if (!allow(player, key, policy, entry, itemPair, true)
                    || !eggTarget(event, block, key, policy, entry, itemPair)) {
                event.setCancelled(true);
                return;
            }
            if (player.isSneaking() || plain) return;
        }
        if (type == Material.DRAGON_EGG) return;
        if (plain && material.isBlock() && !isAir(material)) {
            if (!allow(player, key, policy, entry, blockPair, false)) event.setUseInteractedBlock(Event.Result.DENY);
            return;
        }
        useBlock(event, block, type, key, policy, entry, blockPair);
    }

    private void useBlock(PlayerInteractEvent event, Block block, Material type, String key, IslandPolicy policy,
                          @Nullable Entry entry, Match blockPair) {
        var player = event.getPlayer();
        if (event.getMaterial() == Material.BUCKET && type == Material.OBSIDIAN) {
            if (!allow(player, key, policy, entry, policy.classifier().fixed(Key.BUCKET), true)) event.setCancelled(true);
            return;
        }
        if ("sign".equals(blockPair.primary().key()) && isBoundSign(block)) return;
        if (!allow(player, key, policy, entry, blockPair, true)) event.setCancelled(true);
    }

    private static boolean isAir(Material m) {
        return m == Material.AIR || m == Material.CAVE_AIR || m == Material.VOID_AIR;
    }

    private static boolean isBoundSign(Block block) {
        return block.getState(false) instanceof Sign sign && sign.isWaxed()
                && !sign.getPersistentDataContainer().isEmpty();
    }

    private boolean eggTarget(PlayerInteractEvent event, Block block, String key, IslandPolicy policy,
                              @Nullable Entry source, Match pair) {
        if (!"egg".equals(pair.primary().key())) return true;
        int x = block.getX() + event.getBlockFace().getModX();
        int z = block.getZ() + event.getBlockFace().getModZ();
        return source != null && source.island.area().contains(x, z)
                || allow(event.getPlayer(), key, policy, entry(x, z), pair, true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void fill(PlayerBucketFillEvent e) { check(e, e.getPlayer(), e.getBlock(), Key.BUCKET); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void empty(PlayerBucketEmptyEvent e) { check(e, e.getPlayer(), e.getBlock(), Key.BUCKET); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void book(PlayerTakeLecternBookEvent e) { check(e, e.getPlayer(), e.getLectern().getBlock(), Key.CONTAINER); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void drop(PlayerDropItemEvent e) { if (!allowEntity(e.getPlayer(), e.getItemDrop(), Key.DROP)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void pick(EntityPickupItemEvent e) { if (e.getEntity() instanceof Player p && !allowEntity(p, e.getItem(), Key.PICKUP)) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hang(HangingPlaceEvent e) {
        Player p = e.getPlayer();
        if (p == null) return;
        Block b = e.getBlock();
        var f = e.getBlockFace();
        if (!allow(p, b.getWorld(), b.getX() + f.getModX(), b.getZ() + f.getModZ(), Key.ENTITY_PLACE)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void entityPlace(EntityPlaceEvent e) { if (e.getPlayer() != null && !allowEntity(e.getPlayer(), e.getEntity(), Key.ENTITY_PLACE)) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hangingBreak(HangingBreakByEntityEvent e) {
        Player p = WorldRules.player(e.getRemover());
        if (p != null && !allowEntity(p, e.getEntity(), Key.ENTITY_BREAK)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void vehicle(VehicleDestroyEvent e) {
        Player p = WorldRules.player(e.getAttacker());
        if (p != null && !allowEntity(p, e.getVehicle(), Key.ENTITY_BREAK)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void armor(PlayerArmorStandManipulateEvent e) { if (!allowEntity(e.getPlayer(), e.getRightClicked(), Key.ENTITY_BREAK)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void leash(PlayerLeashEntityEvent e) { if (!allowEntity(e.getPlayer(), e.getEntity(), Key.LEASH)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void unleash(PlayerUnleashEntityEvent e) { if (!allowEntity(e.getPlayer(), e.getEntity(), Key.LEASH)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void breed(EntityEnterLoveModeEvent e) { if (e.getHumanEntity() instanceof Player p && !allowEntity(p, e.getEntity(), Key.BREED)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void mount(EntityMountEvent e) { if (e.getEntity() instanceof Player p && !allowEntity(p, e.getMount(), Key.VEHICLE)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void catchEntity(PlayerBucketEntityEvent e) { if (!allowEntity(e.getPlayer(), e.getEntity(), Key.BUCKET)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void click(InventoryClickEvent e) { inventory(e); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void drag(InventoryDragEvent e) { inventory(e); }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true) public void open(InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p) checkInventory(e, p, e.getInventory()); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void entity(PlayerInteractEntityEvent e) {
        Entity target = e.getRightClicked();
        String key = sky.skyWorlds.canonicalKey(target.getWorld());
        if (key == null) return;
        var entry = entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null || entry.frozen()) {
            e.setCancelled(true);
            deny(e.getPlayer(), entry, null);
            return;
        }
        var policy = sky.flags.policy(key);
        ItemStack stack = e.getPlayer().getInventory().getItem(e.getHand());
        var pair = policy.classifier().classifyInteractEntity(target, stack, stack.getType(), items);
        if (!allow(e.getPlayer(), key, policy, entry, pair, true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void fish(PlayerFishEvent e) {
        Player p = e.getPlayer();
        Entity caught = e.getCaught();
        Entity target = caught == null ? e.getHook() : caught;
        if (!allowEntity(p, p, Key.FISH) || !canCatch(p, target)) e.setCancelled(true);
    }

    private boolean canCatch(Player player, Entity target) {
        String key = sky.skyWorlds.canonicalKey(target.getWorld());
        if (key == null) return true;
        var entry = entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null || entry.frozen()) return deny(player, entry, null);
        var policy = sky.flags.policy(key);
        var data = sky.repo.cached(entry);
        var access = data == null ? null : data.world(key);
        if (!check(player, policy, entry, access, policy.classifier().fixed(Key.FISH), true)) return false;
        return !(target instanceof Player) || check(player, policy, entry, access, policy.classifier().fixed(Key.PVP), true);
    }

    private void inventory(InventoryInteractEvent e) {
        if (e.getWhoClicked() instanceof Player player) checkInventory(e, player, e.getView().getTopInventory());
    }

    private void checkInventory(Cancellable e, Player player, Inventory inventory) {
        var holder = inventory.getHolder(false);
        if (!(holder instanceof Container || holder instanceof DoubleChest || holder instanceof Entity && !(holder instanceof Player))) return;
        InventoryOps.forEachPosition(inventory, new ContainerCheck(e, player, holder));
    }

    private final class ContainerCheck implements InventoryOps.BlockPosConsumer {
        private final Cancellable event;
        private final Player player;
        private final InventoryHolder holder;
        private @Nullable World checkedWorld;
        private @Nullable Entry checked;

        ContainerCheck(Cancellable event, Player player, InventoryHolder holder) {
            this.event = event;
            this.player = player;
            this.holder = holder;
        }

        @Override
        public void accept(World world, int x, int z) {
            if (event.isCancelled()) return;
            if (world == checkedWorld && checked != null && checked.island.area().contains(x, z)) return;
            String key = sky.skyWorlds.canonicalKey(world);
            if (key == null) return;
            var entry = entry(x, z);
            if (entry == null || entry.frozen()) {
                event.setCancelled(true);
                deny(player, entry, null);
                return;
            }
            var policy = sky.flags.policy(key);
            if (!allow(player, key, policy, entry, policy.classifier().classifyContainer(holder), true)) {
                event.setCancelled(true);
                return;
            }
            checkedWorld = world;
            checked = entry;
        }
    }
}

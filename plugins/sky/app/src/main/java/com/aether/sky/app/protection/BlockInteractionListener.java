package com.aether.sky.app.protection;

import com.aether.engine.spatial.SpatialProbe;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.ActionTargetClassifier.Match;
import com.aether.sky.app.permission.CompiledPermissions;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import io.papermc.paper.event.player.PlayerFlowerPotManipulateEvent;
import io.papermc.paper.event.player.PlayerOpenSignEvent;
import org.bukkit.event.block.BlockReceiveGameEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerBucketEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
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
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerTakeLecternBookEvent;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.function.Predicate;

final class BlockInteractionListener implements Listener {
    private final IslandProtection gate;
    private final Predicate<Block> boundSign;

    BlockInteractionListener(IslandProtection gate, Predicate<Block> boundSign) {
        this.gate = gate;
        this.boundSign = boundSign;
    }

    private void check(Cancellable event, Player player, Block block, Key action) {
        if (!gate.allow(player, block.getWorld(), block.getX(), block.getZ(), action)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        var entry = gate.entry(block.getX(), block.getZ());
        if (entry == null && gate.outside(event.getPlayer(), dim, block.getX(), block.getZ(), Key.BREAK)) return;
        if (entry == null || entry.frozen()) {
            event.setCancelled(true);
            gate.deny(event.getPlayer(), entry, null);
            return;
        }
        var policy = entry.access().policy(dim.index());
        var rights = entry.access().permissions(event.getPlayer().getUniqueId());
        var c = policy.classifier();
        if (c.unrestricted(rights, dim.index(), ActionSlot.BREAK)) return;
        var pair = c.classifyBreak(block.getType(), c.customBreak() ? gate.blocks.identify(block) : null);
        if (!gate.check(event.getPlayer(), dim, entry, rights, pair, true)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        World world = placed.getWorld();
        var dim = gate.worlds.find(world);
        if (dim == null) return;
        Player player = event.getPlayer();
        var initial = gate.entry(placed.getX(), placed.getZ());
        if (initial == null && outsidePlace(event, dim, placed)) return;
        if (initial == null || initial.frozen()) {
            event.setCancelled(true);
            gate.deny(player, initial, null);
            return;
        }
        if (!BoundaryListener.contained(initial.island().area(), placed)) {
            event.setCancelled(true);
            return;
        }
        var policy = initial.access().policy(dim.index());
        var rights = initial.access().permissions(player.getUniqueId());
        boolean free = policy.classifier().unrestricted(rights, dim.index(), ActionSlot.PLACE);
        if (event instanceof BlockMultiPlaceEvent multi) {
            if (!multiPlace(multi, dim, policy, initial, rights, free)) event.setCancelled(true);
        } else if (!free) {
            var classifier = policy.classifier();
            String id = classifier.customPlace() ? gate.items.identify(event.getItemInHand()) : null;
            if (!gate.check(player, dim, initial, rights, classifier.classifyPlace(placed.getType(), id), true)) event.setCancelled(true);
        }
    }

    private boolean outsidePlace(BlockPlaceEvent event, WorldEntry dim, Block block) {
        var player = event.getPlayer();
        if (!gate.outside(player, dim, block.getX(), block.getZ(), Key.PLACE)) return false;
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (var state : multi.getReplacedBlockStates()) {
                if (state.getWorld() != dim.world()
                        || !gate.outsideOnly(player, dim, state.getX(), state.getZ(), Key.PLACE)) return false;
            }
        }
        return true;
    }

    private boolean multiPlace(BlockMultiPlaceEvent event, WorldEntry dim, IslandPolicy policy, Entry initial, @Nullable CompiledPermissions rights, boolean free) {
        var classifier = policy.classifier();
        boolean identify = classifier.customPlace();
        String id = null;
        for (var state : event.getReplacedBlockStates()) {
            if (state.getWorld() != dim.world()) return false;
            boolean inside = initial.island().area().contains(state.getX(), state.getZ());
            if (inside && free) continue;
            var target = inside ? initial : gate.entry(state.getX(), state.getZ());
            if (identify) {
                id = gate.items.identify(event.getItemInHand());
                identify = false;
            }
            var match = classifier.classifyPlace(state.getBlock().getType(), id);
            boolean allowed = inside ? gate.check(event.getPlayer(), dim, initial, rights, match, true)
                    : gate.allow(event.getPlayer(), dim, target, match, true);
            if (!allowed) return false;
        }
        return true;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.useInteractedBlock() == Event.Result.DENY && event.useItemInHand() == Event.Result.DENY) return;
        Block block = event.getClickedBlock();
        if (block == null) {
            if (event.getAction() == Action.RIGHT_CLICK_AIR) rightClickAir(event);
            return;
        }
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        Material type = block.getType();
        if (!interaction(event, type)) return;
        if (!gate.sky.ready()) {
            event.setCancelled(true);
            return;
        }
        var entry = gate.entry(block.getX(), block.getZ());
        var policy = entry == null ? gate.flags.policy(dim.index()) : entry.access().policy(dim.index());
        if (entry == null && interactOutside(event, dim, block)) return;
        interactBlock(event, block, type, dim, entry, policy);
    }

    private static boolean interaction(PlayerInteractEvent event, Material type) {
        return event.getAction() == Action.RIGHT_CLICK_BLOCK || event.getAction() == Action.PHYSICAL || type == Material.DRAGON_EGG;
    }

    private boolean interactOutside(PlayerInteractEvent event, WorldEntry dim, Block block) {
        if (!gate.outside(event.getPlayer(), dim, block.getX(), block.getZ(), Key.INTERACT)) return false;
        if (!gate.bypass.test(event.getPlayer())) event.setUseItemInHand(Event.Result.DENY);
        return true;
    }

    private void interactBlock(PlayerInteractEvent event, Block block, Material type, WorldEntry dim,
                               @Nullable Entry entry, IslandPolicy policy) {
        var rights = entry == null || entry.frozen() ? null : entry.access().permissions(event.getPlayer().getUniqueId());
        var c = policy.classifier();
        if (event.getAction() == Action.PHYSICAL) {
            var pair = c.classifyPhysical(type, c.customPhysical() ? gate.blocks.identify(block) : null);
            if (!gate.check(event.getPlayer(), dim, entry, rights, pair, true)) event.setCancelled(true);
            return;
        }
        if (canSkipInteraction(event, block, dim, entry, rights, c)) return;
        var pair = c.classifyInteractBlock(type, c.customInteract() ? gate.blocks.identify(block) : null);
        if (type == Material.DRAGON_EGG) {
            if (!gate.check(event.getPlayer(), dim, entry, rights, pair, true)) event.setCancelled(true);
            if (event.useInteractedBlock() == Event.Result.DENY) return;
        }
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK) rightClick(event, block, type, dim, policy, entry, rights, pair);
    }

    private static boolean canSkipInteraction(PlayerInteractEvent event, Block block, WorldEntry dim,
                                              @Nullable Entry entry, @Nullable CompiledPermissions rights,
                                              com.aether.sky.app.permission.ActionTargetClassifier classifier) {
        return entry != null && classifier.unrestricted(rights, dim.index(), ActionSlot.INTERACT_BLOCK)
                && entry.island().area().contains(block.getX() + event.getBlockFace().getModX(),
                block.getZ() + event.getBlockFace().getModZ());
    }

    private void rightClickAir(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        var dim = gate.worlds.find(player.getWorld());
        if (dim == null) return;
        if (!gate.sky.ready()) {
            event.setUseItemInHand(Event.Result.DENY);
            return;
        }
        int x = NumberConversions.floor(player.getX()), z = NumberConversions.floor(player.getZ());
        var entry = gate.entry(x, z);
        var policy = entry == null ? gate.flags.policy(dim.index()) : entry.access().policy(dim.index());
        var pair = policy.classifier().classifyUseItem(event.getItem(), event.getMaterial(), gate.items);
        if (pair == null || entry == null && gate.outside(player, dim, x, z, pair)) return;
        if (!gate.allow(player, dim, entry, pair, true)) event.setUseItemInHand(Event.Result.DENY);
    }

    private void rightClick(PlayerInteractEvent event, Block block, Material type, WorldEntry dim, IslandPolicy policy,
                            @Nullable Entry entry, @Nullable CompiledPermissions rights, Match blockPair) {
        Player player = event.getPlayer();
        Material material = event.getMaterial();
        var classifier = policy.classifier();
        boolean plain = blockPair == classifier.defaults(ActionSlot.INTERACT_BLOCK);
        if (isDefaultContainer(plain, block)) {
            blockPair = classifier.fixed(Key.CONTAINER);
            plain = false;
        }
        var itemPair = classifier.classifyUseItem(event.getItem(), material, gate.items);
        if (itemPair != null) {
            if (!gate.check(player, dim, entry, rights, itemPair, true)
                    || !eggTarget(event, block, dim, entry, itemPair)) {
                event.setCancelled(true);
                return;
            }
            if (player.isSneaking() || plain) return;
        }
        if (type == Material.DRAGON_EGG) return;
        if (plain && material.isBlock() && !isAir(material)) {
            if (!gate.check(player, dim, entry, rights, blockPair, false)) event.setUseInteractedBlock(Event.Result.DENY);
            return;
        }
        useBlock(event, block, type, dim, policy, entry, rights, blockPair);
    }

    private void useBlock(PlayerInteractEvent event, Block block, Material type, WorldEntry dim, IslandPolicy policy,
                          @Nullable Entry entry, @Nullable CompiledPermissions rights, Match blockPair) {
        var player = event.getPlayer();
        if (event.getMaterial() == Material.BUCKET && type == Material.OBSIDIAN) {
            if (!gate.check(player, dim, entry, rights, policy.classifier().bucket(Material.BUCKET, type), true)) {
                event.setCancelled(true);
            }
            return;
        }
        if ("sign".equals(blockPair.primary().key()) && event.getHand() == org.bukkit.inventory.EquipmentSlot.HAND
                && boundSign.test(block)) return;
        if (!gate.check(player, dim, entry, rights, blockPair, true)) event.setCancelled(true);
    }

    private static boolean isDefaultContainer(boolean plain, Block block) {
        return plain && SpatialProbe.hasBlockEntityIfLoaded(block.getWorld(), block.getX(), block.getY(), block.getZ())
                && block.getState(false) instanceof InventoryHolder;
    }

    private static boolean isAir(Material m) {
        return m == Material.AIR || m == Material.CAVE_AIR || m == Material.VOID_AIR;
    }

    private boolean eggTarget(PlayerInteractEvent event, Block block, WorldEntry dim,
                              @Nullable Entry source, Match pair) {
        if (!"egg".equals(pair.primary().key())) return true;
        int x = block.getX() + event.getBlockFace().getModX();
        int z = block.getZ() + event.getBlockFace().getModZ();
        return source != null && source.island().area().contains(x, z)
                || gate.allow(event.getPlayer(), dim, gate.entry(x, z), pair, true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerBucketFill(PlayerBucketFillEvent e) {
        bucket(e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerBucketEmpty(PlayerBucketEmptyEvent e) {
        bucket(e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerTakeLecternBook(PlayerTakeLecternBookEvent e) {
        check(e, e.getPlayer(), e.getLectern().getBlock(), Key.CONTAINER);
    }

    private void bucket(PlayerBucketEvent event) {
        var block = event.getBlock();
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        var entry = gate.entry(block.getX(), block.getZ());
        if (entry == null && gate.outside(event.getPlayer(), dim, block.getX(), block.getZ(), Key.BUCKET)) return;
        if (entry == null || entry.frozen()) {
            event.setCancelled(true);
            gate.deny(event.getPlayer(), entry, null);
            return;
        }
        var classifier = entry.access().policy(dim.index()).classifier();
        var match = classifier.bucket(event.getBucket(), event.getBlockClicked().getType());
        if (!gate.allow(event.getPlayer(), dim, entry, match, true)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent e) {
        check(e, e.getPlayer(), e.getBlock(), Key.SIGN);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onOpenSign(PlayerOpenSignEvent e) {
        check(e, e.getPlayer(), e.getSign().getBlock(), Key.SIGN);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFlowerPot(PlayerFlowerPotManipulateEvent e) {
        check(e, e.getPlayer(), e.getFlowerpot(), Key.INTERACT);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSculk(BlockReceiveGameEvent e) {
        var actor = IslandProtection.responsiblePlayer(e.getEntity());
        if (actor != null) check(e, actor, e.getBlock(), Key.SCULK_TRIGGER);
    }
}

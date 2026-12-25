package com.aether.gameplay.protection;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Package-private pre-{@link EventPriority#MONITOR} synthetic Bukkit event probe used as a
 * fallback when all registered {@link ProtectionProvider}s return {@link ProviderDecision#ABSTAIN}.
 * Caches pre-{@code MONITOR} listener slices per {@link HandlerList} (automatically refreshing
 * whenever {@code HandlerList.bake()} swaps the raw listener array), guarded by Java 25
 * {@link ScopedValue} recursion protection and Folia region-ownership checks.
 */
final class ProtectionProbe {

    private record FilteredListeners(RegisteredListener[] rawRef, RegisteredListener[] preMonitor) {}

    private static final Logger LOGGER = LoggerFactory.getLogger(ProtectionProbe.class);
    private static final ScopedValue<Boolean> PROBING = ScopedValue.newInstance();

    private final ConcurrentHashMap<HandlerList, FilteredListeners> listenerCache = new ConcurrentHashMap<>(8);

    ProtectionProbe() {}

    static boolean isProbing() {
        return PROBING.isBound() && Boolean.TRUE.equals(PROBING.get());
    }

    void clearCache() {
        listenerCache.clear();
    }

    ProtectionVerdict probe(
            Player player, World world, int blockX, int blockY, int blockZ, ProtectionAction action
    ) {
        if (isProbing() || Bukkit.getServer() == null) return ProtectionVerdict.DEFAULT_ALLOW;
        if (action == ProtectionAction.DAMAGE_ENTITY || action == ProtectionAction.DAMAGE_PLAYER) {
            return ProtectionVerdict.DEFAULT_ALLOW;
        }
        if (!Bukkit.isOwnedByCurrentRegion(world, blockX, blockY, blockZ)
                || !world.isChunkLoaded(blockX >> 4, blockZ >> 4)) {
            return ProtectionVerdict.DEFAULT_ALLOW;
        }
        Block block = world.getBlockAt(blockX, blockY, blockZ);
        return ScopedValue.where(PROBING, Boolean.TRUE).call(() -> switch (action) {
            case BREAK, CUSTOM_BLOCK_BREAK, FURNITURE_BREAK -> probeBreak(player, block);
            case PLACE, CUSTOM_BLOCK_PLACE, FURNITURE_PLACE, CREATE_SHOP -> probePlace(player, world, block, blockX, blockY, blockZ);
            case OPEN_CONTAINER, INTERACT, CUSTOM_BLOCK_INTERACT, FURNITURE_INTERACT, TRADE_SHOP -> probeInteract(player, block);
            case DAMAGE_ENTITY, DAMAGE_PLAYER -> ProtectionVerdict.DEFAULT_ALLOW;
        });
    }

    RegisteredListener[] preMonitorListeners(HandlerList handlers) {
        RegisteredListener[] raw = handlers.getRegisteredListeners();
        FilteredListeners cached = listenerCache.get(handlers);
        if (cached != null && cached.rawRef() == raw) return cached.preMonitor();
        RegisteredListener[] filtered = filterPreMonitor(raw);
        listenerCache.put(handlers, new FilteredListeners(raw, filtered));
        return filtered;
    }

    private static RegisteredListener[] filterPreMonitor(RegisteredListener[] raw) {
        int count = 0;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i].getPriority() != EventPriority.MONITOR) count++;
        }
        if (count == raw.length) return raw;
        RegisteredListener[] out = new RegisteredListener[count];
        for (int i = 0, w = 0; i < raw.length; i++) {
            if (raw[i].getPriority() != EventPriority.MONITOR) out[w++] = raw[i];
        }
        return out;
    }

    private ProtectionVerdict probeBreak(Player player, Block block) {
        BlockBreakEvent event = new BlockBreakEvent(block, player);
        event.setDropItems(false);
        event.setExpToDrop(0);
        dispatchPreMonitor(event);
        return event.isCancelled() ? ProtectionVerdict.EVENT_PROBE_DENY : ProtectionVerdict.EVENT_PROBE_ALLOW;
    }

    private ProtectionVerdict probePlace(
            Player player, World world, Block block, int x, int y, int z
    ) {
        Block against = (y > world.getMinHeight() && Bukkit.isOwnedByCurrentRegion(world, x, y - 1, z))
                ? world.getBlockAt(x, y - 1, z)
                : block;
        BlockPlaceEvent event = new BlockPlaceEvent(
                block, block.getState(), against, new ItemStack(Material.STONE), player, true, EquipmentSlot.HAND
        );
        dispatchPreMonitor(event);
        return (event.isCancelled() || !event.canBuild())
                ? ProtectionVerdict.EVENT_PROBE_DENY : ProtectionVerdict.EVENT_PROBE_ALLOW;
    }

    private ProtectionVerdict probeInteract(Player player, Block block) {
        PlayerInteractEvent event = new PlayerInteractEvent(
                player, Action.RIGHT_CLICK_BLOCK, null, block, BlockFace.UP, EquipmentSlot.HAND
        );
        dispatchPreMonitor(event);
        return event.useInteractedBlock() == Event.Result.DENY
                ? ProtectionVerdict.EVENT_PROBE_DENY : ProtectionVerdict.EVENT_PROBE_ALLOW;
    }

    private void dispatchPreMonitor(Event event) {
        RegisteredListener[] listeners = preMonitorListeners(event.getHandlers());
        for (int i = 0; i < listeners.length; i++) {
            RegisteredListener rl = listeners[i];
            if (!rl.getPlugin().isEnabled()) continue;
            try {
                rl.callEvent(event);
            } catch (Exception ex) {
                LOGGER.warn("Protection probe listener {} threw while checking {}",
                        rl.getPlugin().getName(), event.getEventName(), ex);
            }
        }
    }
}

package com.aether.sky.addon.warps;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.gameplay.common.SignBinding;
import com.aether.sky.api.SkyService;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

record WarpSigns(SkyService sky, Supplier<@Nullable WarpStore> storeSupplier, SignBinding binding, NamespacedKey key) implements Listener {
    private static final String DEFAULT_HEADER = "[skywarp]";

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void write(SignChangeEvent e) {
        WarpStore store = storeSupplier.get();
        if (store == null) return;
        var p = e.getPlayer();
        String header = SafeMiniMessage.plainText(e.line(0)).strip().toLowerCase(Locale.ROOT);
        if (!DEFAULT_HEADER.equals(header) && !header.equalsIgnoreCase(sky.text(p, "addons.sign"))) return;
        var b = e.getBlock();
        var island = sky.at(b.getWorld().getUID(), b.getX(), b.getZ());
        if (island == null || !sky.allowed(island.id(), b.getWorld(), p.getUniqueId(), WarpsPlugin.MANAGE)) return;
        String label = SafeMiniMessage.plainText(e.line(1)).strip();
        for (Warp w : store.ofIsland(island.id())) {
            if (!w.listing().label().equalsIgnoreCase(label)) continue;
            binding.bind(b, e.getSide(), e.lines(), key, w.id(),
                    () -> store == storeSupplier.get() && store.entries.get(w.id()) == w
                            && sky.allowed(island.id(), b.getWorld(), p.getUniqueId(), WarpsPlugin.MANAGE),
                    () -> p.sendMessage(sky.message("addons.sign-bound")));
            return;
        }
        p.sendMessage(sky.message("addons.ineligible"));
    }

    @Nullable UUID resolve(org.bukkit.block.Block block) {
        var store = storeSupplier.get();
        if (store == null || !Tag.ALL_SIGNS.isTagged(block.getType())) return null;
        var id = binding.read(block, key);
        var warp = id == null ? null : store.entries.get(id);
        if (warp == null) return null;
        var island = sky.at(block.getWorld().getUID(), block.getX(), block.getZ());
        return island != null && island.id().equals(warp.island()) ? id : null;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void use(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        var b = e.getClickedBlock();
        if (b == null || sky.dimension(b.getWorld()) == null) return;
        var id = resolve(b);
        if (id == null) return;
        e.setCancelled(true);
        sky.commands().run(e.getPlayer(), "warp", "go " + id);
    }
}

package com.aether.sky.addon.warps;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.gameplay.common.SignBinding;
import com.aether.sky.api.SkyService;
import org.bukkit.NamespacedKey;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;

record WarpSigns(SkyService sky, WarpStore store, SignBinding binding, NamespacedKey key) implements Listener {
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void write(SignChangeEvent e) {
        var p = e.getPlayer();
        if (!SafeMiniMessage.plainText(e.line(0)).equalsIgnoreCase(sky.text(p, "addons.sign"))) return;
        var b = e.getBlock();
        var island = sky.at(b.getWorld().getUID(), b.getX(), b.getZ());
        if (island == null || !sky.allowed(island.id(), p.getUniqueId(), WarpsPlugin.MANAGE)) return;
        String label = SafeMiniMessage.plainText(e.line(1));
        for (var w : store.entries.values()) {
            if (!w.island().equals(island.id()) || !w.listing().label().equals(label)) continue;
            binding.bind(b, e.getSide(), e.lines(), key, w.id());
            p.sendMessage(sky.text(p, "addons.sign-bound"));
            return;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void use(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        var b = e.getClickedBlock();
        if (b == null || !org.bukkit.Tag.ALL_SIGNS.isTagged(b.getType())) return;
        var id = binding.read(b, key);
        if (id == null) return;
        e.setCancelled(true);
        sky.commands().run(e.getPlayer(), "warp", "go " + id);
    }
}

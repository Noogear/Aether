package com.aether.sky.addon.warps;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.gameplay.common.SignBinding;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

record WarpSigns(WarpsPlugin plugin, SkyService sky, WarpPlaza plaza, Supplier<@Nullable WarpStore> storeSupplier,
                 SignBinding binding, NamespacedKey key) implements Listener {
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void write(SignChangeEvent e) {
        var cfg = plugin.config().signs();
        var store = storeSupplier.get();
        if (!cfg.enabled() || store == null || !sky.ready()) return;
        var p = e.getPlayer();
        String header = SafeMiniMessage.plainText(e.line(0)).strip();
        if (!cfg.header().equalsIgnoreCase(header) && !(cfg.equals(WarpConfig.Signs.DEFAULT)
                && header.equalsIgnoreCase(sky.text(p, "addons.sign")))) return;
        var block = e.getBlock();
        var source = sky.at(block.getWorld().getUID(), block.getX(), block.getZ());
        UUID actor = p.getUniqueId();
        if (source == null || !sky.allowed(source.id(), block.getWorld(), actor, WarpsPlugin.MANAGE)) return;
        String second = SafeMiniMessage.plainText(e.line(1)).strip();
        String third = SafeMiniMessage.plainText(e.line(2)).strip();
        Warp w = target(store, source, second, third);
        if (w == null) {
            p.sendMessage(sky.message("addons.ineligible"));
            return;
        }
        bind(e, cfg, source, actor, block, store, w);
    }

    private void bind(SignChangeEvent e, WarpConfig.Signs cfg, Island source, UUID actor, Block block, WarpStore store, Warp w) {
        binding.bind(block, e.getSide(), e.lines(), key, w.id(), () -> {
                    Warp latest = store.entries.get(w.id());
                    return cfg.equals(plugin.config().signs()) && store == storeSupplier.get()
                            && latest != null && latest.revision() == w.revision() && canBind(store, source, latest)
                            && sky.allowed(source.id(), block.getWorld(), actor, WarpsPlugin.MANAGE);
                },
                () -> {
                    if (w.id().equals(binding.read(block, key))) {
                        draw(block, w);
                        sky.notifyPlayer(actor, "addons.sign-bound");
                    }
                });
    }

    private @Nullable Warp target(WarpStore store, Island source, String ownerOrName, String third) {
        for (Warp w : store.byLabel(third.isEmpty() ? ownerOrName : third)) {
            if (third.isEmpty() || ownerOrName.isEmpty()) {
                if (source.id().equals(w.island())) return w;
                continue;
            }
            Island target = sky.island(w.island());
            if (target != null && ownerOrName.equalsIgnoreCase(plaza.ownerName(target)) && canBind(store, source, w)) return w;
        }
        return null;
    }

    private boolean canBind(WarpStore store, Island source, Warp w) {
        return source.id().equals(w.island()) || store.publiclyOpen(w, System.currentTimeMillis());
    }

    @Nullable Warp resolve(Block block) {
        var store = storeSupplier.get();
        if (store == null || !plugin.config().signs().enabled() || !Tag.ALL_SIGNS.isTagged(block.getType())) return null;
        var id = binding.read(block, key);
        var warp = id == null ? null : store.entries.get(id);
        if (warp == null) return null;
        var source = sky.at(block.getWorld().getUID(), block.getX(), block.getZ());
        return source != null && canBind(store, source, warp) ? warp : null;
    }

    private void draw(Block block, Warp warp) {
        Island island = sky.island(warp.island());
        if (island == null || !(block.getState() instanceof Sign sign)) return;
        long price = plugin.config().visit().enabled() ? warp.listing().price() : 0;
        List<Component> lines = List.of(Component.text(plugin.config().signs().header(), NamedTextColor.DARK_AQUA),
                Component.text(plaza.ownerName(island), NamedTextColor.DARK_GRAY),
                Component.text(warp.listing().label(), NamedTextColor.DARK_BLUE),
                Component.text(price == 0 ? sky.text(null, "menus.free") : sky.formatMoney(price), NamedTextColor.DARK_GREEN));
        boolean front = update(sign.getSide(Side.FRONT), lines);
        boolean back = update(sign.getSide(Side.BACK), lines);
        if (front || back) sign.update(false, false);
    }

    private static boolean update(SignSide side, List<Component> lines) {
        if (lines.equals(side.lines())) return false;
        for (int i = 0; i < 4; i++) side.line(i, lines.get(i));
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void use(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        var block = e.getClickedBlock();
        if (block == null || !sky.ready() || sky.dimension(block.getWorld()) == null) return;
        Warp warp = resolve(block);
        if (warp == null) return;
        e.setCancelled(true);
        draw(block, warp);
        sky.commands().run(e.getPlayer(), "warp", "go " + warp.id());
    }
}

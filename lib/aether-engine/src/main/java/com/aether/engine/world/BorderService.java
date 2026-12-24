package com.aether.engine.world;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket;
import net.minecraft.world.level.border.WorldBorder;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Sends per-player borders without altering the server world's collision bounds. */
public final class BorderService {
    /** Client border state derived from the direction of the size interpolation. */
    public enum Color { BLUE, GREEN, RED }

    private final NativePacketAccess packets;
    private final Set<UUID> visible = ConcurrentHashMap.newKeySet();

    public BorderService(PacketTransport transport) {
        packets = EngineInternals.packetsOf(transport);
    }

    public void show(Player player, double x, double z, double diameter, Color color, int warnings, int seconds) {
        if (!Double.isFinite(x) || !Double.isFinite(z) || !(diameter >= 1 && diameter <= WorldBorder.MAX_SIZE)
                || warnings < 0 || seconds < 0) throw new IllegalArgumentException("Invalid border");
        var connection = packets.resolveConnection(player);
        if (connection == null || !packets.isPlayReady(connection)) return;
        WorldBorder border = new WorldBorder();
        border.setCenter(x, z);
        border.setWarningBlocks(warnings);
        border.setWarningTime(seconds);
        if (color == Color.BLUE) border.setSize(diameter);
        else border.lerpSizeBetween(diameter + (color == Color.GREEN ? -0.1 : 0.1), diameter, 1L << 50, 0);
        packets.writePacket(connection, new ClientboundInitializeBorderPacket(border));
        visible.add(player.getUniqueId());
    }

    public void clear(Player player) {
        if (!visible.remove(player.getUniqueId())) return;
        var connection = packets.resolveConnection(player);
        if (connection != null && packets.isPlayReady(connection)) {
            WorldBorder border = ((CraftWorld) player.getWorld()).getHandle().getWorldBorder();
            packets.writePacket(connection, new ClientboundInitializeBorderPacket(border));
        }
    }

    public Registration registerEvents(Plugin plugin) {
        Listener listener = new Listener() {
            @EventHandler
            public void quit(PlayerQuitEvent event) { visible.remove(event.getPlayer().getUniqueId()); }

            @EventHandler
            public void changed(PlayerChangedWorldEvent event) { clear(event.getPlayer()); }
        };
        plugin.getServer().getPluginManager().registerEvents(listener, plugin);
        return () -> {
            HandlerList.unregisterAll(listener);
            visible.clear();
        };
    }
}

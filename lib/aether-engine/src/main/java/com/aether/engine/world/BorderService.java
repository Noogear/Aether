package com.aether.engine.world;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket;
import net.minecraft.world.level.border.WorldBorder;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/** Sends per-player borders without altering the server world's collision bounds. */
@ThreadSafe
public final class BorderService {
    /** Client border state derived from the direction of the size interpolation. */
    public enum Color { BLUE, GREEN, RED }

    record Display(UUID world, double x, double z, double diameter, Color color, int warnings, int seconds) {}

    @FunctionalInterface
    interface BorderWriter {
        boolean send(Player player, @Nullable Display display);
    }

    private final BorderWriter writer;
    private final SessionRegistry sessions;
    private final SessionKey<Display> displayKey;

    public BorderService(PacketTransport transport) {
        this(transport.sessions(), writer(transport.sessions().requireCapability(NativePacketAccess.class)));
    }

    BorderService(SessionRegistry sessions, BorderWriter writer) {
        this.sessions = sessions;
        this.writer = writer;
        this.displayKey = this.sessions.keys().register("aether:border_state", null, null, false);
    }

    public void show(Player player, double x, double z, double diameter, Color color, int warnings, int seconds) {
        if (!Double.isFinite(x) || !Double.isFinite(z) || !(diameter >= 1 && diameter <= WorldBorder.MAX_SIZE)
                || warnings < 0 || seconds < 0) throw new IllegalArgumentException("Invalid border");
        AetherSession session = sessions.find(player.getUniqueId());
        if (session == null || !session.matches(player, null)) return;
        var next = new Display(player.getWorld().getUID(), x, z, diameter, Objects.requireNonNull(color), warnings, seconds);
        if (next.equals(session.get(displayKey))) return;
        if (writer.send(player, next)) session.set(displayKey, next);
    }

    public void clear(Player player) {
        AetherSession session = sessions.find(player.getUniqueId());
        if (session == null || !session.matches(player, null)) return;
        var visible = session.get(displayKey);
        if (visible != null && writer.send(player, null)) session.remove(displayKey, visible);
    }

    public Registration registerEvents(Plugin plugin) {
        Registration sessionReg = sessions.addListener(new SessionListener() {
            @Override
            public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId) {
                if (session.remove(displayKey) != null) {
                    writer.send(player, null);
                }
            }
        });
        Listener respawnListener = new Listener() {
            @EventHandler(priority = EventPriority.LOWEST)
            public void respawn(PlayerRespawnEvent event) {
                AetherSession session = sessions.find(event.getPlayer().getUniqueId());
                if (session != null) session.remove(displayKey);
            }
        };
        plugin.getServer().getPluginManager().registerEvents(respawnListener, plugin);
        return () -> {
            sessionReg.close();
            HandlerList.unregisterAll(respawnListener);
            sessions.keys().unregister(displayKey);
        };
    }

    private static BorderWriter writer(NativePacketAccess packets) {
        return (player, display) -> {
            var connection = packets.resolveConnection(player);
            if (connection == null || !packets.isPlayReady(connection)) return false;
            WorldBorder border = display == null
                    ? ((CraftWorld) player.getWorld()).getHandle().getWorldBorder() : border(display);
            return packets.writePacket(connection, new ClientboundInitializeBorderPacket(border));
        };
    }

    private static WorldBorder border(Display display) {
        var border = new WorldBorder();
        border.setCenter(display.x, display.z);
        border.setWarningBlocks(display.warnings);
        border.setWarningTime(display.seconds);
        double size = display.diameter;
        if (display.color == Color.BLUE) border.setSize(size);
        else border.lerpSizeBetween(size + (display.color == Color.GREEN ? -0.1 : 0.1), size, 1L << 50, 0);
        return border;
    }
}

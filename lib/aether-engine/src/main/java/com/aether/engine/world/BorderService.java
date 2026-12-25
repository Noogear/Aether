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

    private final NativePacketAccess packets;
    private final SessionRegistry sessions;
    private final SessionKey<UUID> visibleWorldKey;

    public BorderService(PacketTransport transport) {
        Objects.requireNonNull(transport, "transport");
        this.sessions = transport.sessions();
        this.packets = this.sessions.requireCapability(NativePacketAccess.class);
        this.visibleWorldKey = this.sessions.keys().register("aether:border_state", null, null, false);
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
        AetherSession session = sessions.findOrAttachSynthetic(player.getUniqueId());
        if (session != null) {
            session.set(visibleWorldKey, player.getWorld().getUID());
        }
    }

    public void clear(Player player) {
        AetherSession session = sessions.find(player.getUniqueId());
        if (session == null || session.remove(visibleWorldKey) == null) return;
        sendWorldBorderReset(player);
    }

    public Registration registerEvents(Plugin plugin) {
        Registration sessionReg = sessions.addListener(new SessionListener() {
            @Override
            public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId) {
                if (session.remove(visibleWorldKey) != null) {
                    sendWorldBorderReset(player);
                }
            }
        });
        Listener respawnListener = new Listener() {
            @EventHandler(priority = EventPriority.LOWEST)
            public void respawn(PlayerRespawnEvent event) {
                AetherSession session = sessions.find(event.getPlayer().getUniqueId());
                if (session != null) session.remove(visibleWorldKey);
            }
        };
        plugin.getServer().getPluginManager().registerEvents(respawnListener, plugin);
        return () -> {
            sessionReg.close();
            HandlerList.unregisterAll(respawnListener);
            for (AetherSession session : sessions.onlineSnapshot()) {
                session.remove(visibleWorldKey);
            }
            sessions.keys().unregister(visibleWorldKey);
        };
    }

    private void sendWorldBorderReset(Player player) {
        var connection = packets.resolveConnection(player);
        if (connection != null && packets.isPlayReady(connection)) {
            WorldBorder border = ((CraftWorld) player.getWorld()).getHandle().getWorldBorder();
            packets.writePacket(connection, new ClientboundInitializeBorderPacket(border));
        }
    }
}

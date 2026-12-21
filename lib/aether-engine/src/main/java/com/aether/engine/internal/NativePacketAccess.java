package com.aether.engine.internal;

import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;

/**
 * Engine-internal zero-overhead native packet transport contract shared exclusively between sibling
 * {@code lib:aether-engine} subsystems ({@code protocol}, {@code scene}, {@code world}).
 * <p>
 * Strictly blocked from external modules ({@code aether-gameplay}, {@code aether-host}, {@code plugins/*})
 * by both {@code aether-guard} and L3 {@code BytecodeArchGuard}.
 */
public interface NativePacketAccess {

    void writePacket(Connection connection, Packet<?> packet);

    void sendAtomicBundle(Connection connection, List<Packet<? super ClientGamePacketListener>> packets);

    void broadcastPacket(List<Connection> targets, Packet<? super ClientGamePacketListener> packet);

    /** Non-bundled multi-packet fan-out: encodes each packet once and dispatches 1 EventLoop task per viewer. */
    void broadcastPacketBatch(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets);

    void broadcastAtomicBundle(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets);

    /** Per-viewer encoded broadcast preserving Paper {@code PacketEncoder.ADVENTURE_LOCALE} translations. */
    void broadcastLocalizedPacket(List<Connection> targets, Packet<? super ClientGamePacketListener> packet);

    /** Per-viewer encoded atomic bundle broadcast preserving Paper {@code PacketEncoder.ADVENTURE_LOCALE} translations. */
    void broadcastLocalizedBundle(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets);

    @Nullable Connection resolveConnection(Player player);

    List<Connection> collectPlayConnections(Collection<? extends Player> players);

    boolean isPlayReady(@Nullable Connection connection);
}

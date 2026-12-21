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

    /** Writes a non-bundled multi-packet batch to one viewer in a single Netty EventLoop task. */
    void writePacketBatch(Connection connection, List<Packet<? super ClientGamePacketListener>> packets);

    void sendAtomicBundle(Connection connection, List<Packet<? super ClientGamePacketListener>> packets);

    void broadcastPacket(List<Connection> targets, Packet<? super ClientGamePacketListener> packet);

    /** Non-bundled multi-packet fan-out: encodes each packet once and dispatches 1 EventLoop task per viewer. */
    void broadcastPacketBatch(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets);

    void broadcastAtomicBundle(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets);

    /** Locale-bucketed pre-encoded broadcast preserving Paper {@code PacketEncoder.ADVENTURE_LOCALE} translations. */
    void broadcastLocalizedPacket(List<Connection> targets, Packet<? super ClientGamePacketListener> packet);

    /** Locale-bucketed pre-encoded atomic bundle broadcast preserving {@code PacketEncoder.ADVENTURE_LOCALE}. */
    void broadcastLocalizedBundle(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets);

    /** Pre-encodes a single locale-independent packet into a reusable zero-copy frame (null if server not booted). */
    @Nullable CompiledPacketFrame preEncodePacket(Packet<? super ClientGamePacketListener> packet);

    /** Pre-encodes a locale-independent packet batch (<= 4,096 when bundled) into a reusable zero-copy frame. */
    @Nullable CompiledPacketFrame preEncodeBatch(List<Packet<? super ClientGamePacketListener>> packets, boolean bundled);

    /** Fans out a reusable pre-encoded frame to all Play-ready viewers with zero re-encoding. */
    boolean broadcastCompiled(List<Connection> targets, CompiledPacketFrame frame);

    /** Borrows a thread-local scratch list for synchronous connection collection (pair with {@link #releaseConnectionScratch}). */
    List<Connection> borrowConnectionScratch();

    /** Clears and returns a list previously obtained from {@link #borrowConnectionScratch()}. */
    void releaseConnectionScratch(List<Connection> scratch);

    /** Dispatches off-tick packet generation/encoding onto the transport's shared engine shard loops. */
    void executeOnShard(long routingKey, Runnable task);

    /** Returns whether the caller is currently running on a shard thread owned by this transport. */
    boolean isOnEngineShard();

    @Nullable Connection resolveConnection(Player player);

    List<Connection> collectPlayConnections(Collection<? extends Player> players);

    boolean isPlayReady(@Nullable Connection connection);
}

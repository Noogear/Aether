package com.aether.engine.scene;

import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;

/**
 * Package-private packet delivery seam isolating {@link Connection} resolution, play-state guards,
 * localized vs shared pre-encoded broadcast selection, and frame flush coalescing from scene state logic.
 */
abstract class SceneDelivery {

    abstract boolean isReady(Player player, @Nullable Connection hinted);

    abstract void sendSingle(Player player, @Nullable Connection hinted, Packet<?> packet);

    abstract void sendBundle(Player player, @Nullable Connection hinted, List<Packet<? super ClientGamePacketListener>> packets);

    abstract void broadcastSingle(
            Collection<ManagedScene.ViewerEntry> viewers,
            Packet<? super ClientGamePacketListener> packet,
            boolean localized
    );

    abstract void broadcastBundle(
            Collection<ManagedScene.ViewerEntry> viewers,
            List<Packet<? super ClientGamePacketListener>> packets,
            boolean localized
    );

    final void dispatchBatch(
            Collection<ManagedScene.ViewerEntry> viewers,
            List<Packet<? super ClientGamePacketListener>> batch,
            boolean localized
    ) {
        if (batch.isEmpty() || viewers.isEmpty()) return;
        if (batch.size() == 1) broadcastSingle(viewers, batch.get(0), localized);
        else broadcastBundle(viewers, batch, localized);
    }

    abstract void runInFrame(Runnable work);

    static final class Native extends SceneDelivery {
        private final PacketTransport transport;
        private final NativePacketAccess packets;

        Native(PacketTransport transport, NativePacketAccess packets) {
            this.transport = transport;
            this.packets = packets;
        }

        @Override
        boolean isReady(Player player, @Nullable Connection hinted) {
            return resolve(player, hinted) != null;
        }

        @Override
        void sendSingle(Player player, @Nullable Connection hinted, Packet<?> packet) {
            Connection conn = resolve(player, hinted);
            if (conn != null) packets.writePacket(conn, packet);
        }

        @Override
        void sendBundle(Player player, @Nullable Connection hinted, List<Packet<? super ClientGamePacketListener>> batch) {
            Connection conn = resolve(player, hinted);
            if (conn != null && !batch.isEmpty()) packets.sendAtomicBundle(conn, batch);
        }

        @Override
        void broadcastSingle(
                Collection<ManagedScene.ViewerEntry> viewers,
                Packet<? super ClientGamePacketListener> packet,
                boolean localized
        ) {
            if (viewers.isEmpty()) return;
            if (viewers.size() == 1) {
                ManagedScene.ViewerEntry sole = viewers.iterator().next();
                if (!sole.isReady()) return;
                Connection conn = resolve(sole.player(), sole.connection());
                if (conn != null) packets.writePacket(conn, packet);
                return;
            }
            List<Connection> targets = packets.borrowConnectionScratch();
            try {
                fillConnections(viewers, targets);
                if (targets.isEmpty()) return;
                if (localized) packets.broadcastLocalizedPacket(targets, packet);
                else packets.broadcastPacket(targets, packet);
            } finally {
                packets.releaseConnectionScratch(targets);
            }
        }

        @Override
        void broadcastBundle(
                Collection<ManagedScene.ViewerEntry> viewers,
                List<Packet<? super ClientGamePacketListener>> batch,
                boolean localized
        ) {
            if (batch.isEmpty() || viewers.isEmpty()) return;
            if (viewers.size() == 1) {
                ManagedScene.ViewerEntry sole = viewers.iterator().next();
                if (!sole.isReady()) return;
                Connection conn = resolve(sole.player(), sole.connection());
                if (conn != null) packets.sendAtomicBundle(conn, batch);
                return;
            }
            List<Connection> targets = packets.borrowConnectionScratch();
            try {
                fillConnections(viewers, targets);
                if (targets.isEmpty()) return;
                if (localized) packets.broadcastLocalizedBundle(targets, batch);
                else packets.broadcastAtomicBundle(targets, batch);
            } finally {
                packets.releaseConnectionScratch(targets);
            }
        }

        @Override
        void runInFrame(Runnable work) {
            transport.runInFrame(work);
        }

        private @Nullable Connection resolve(Player player, @Nullable Connection hinted) {
            Connection conn = hinted != null ? hinted : packets.resolveConnection(player);
            return packets.isPlayReady(conn) ? conn : null;
        }

        private void fillConnections(Collection<ManagedScene.ViewerEntry> viewers, List<Connection> out) {
            for (ManagedScene.ViewerEntry entry : viewers) {
                if (!entry.isReady()) continue;
                Connection conn = resolve(entry.player(), entry.connection());
                if (conn != null) out.add(conn);
            }
        }
    }
}

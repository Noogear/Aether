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

    abstract @Nullable Object resolveReady(Player player, @Nullable Connection hinted);

    abstract void sendSingle(Player player, Object readyConn, Packet<?> packet);

    abstract void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> packets);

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
        @Nullable Object resolveReady(Player player, @Nullable Connection hinted) {
            Connection conn = hinted != null ? hinted : packets.resolveConnection(player);
            return packets.isPlayReady(conn) ? conn : null;
        }

        @Override
        void sendSingle(Player player, Object readyConn, Packet<?> packet) {
            packets.writePacket((Connection) readyConn, packet);
        }

        @Override
        void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> batch) {
            packets.sendAtomicBundle((Connection) readyConn, batch);
        }

        @Override
        void broadcastSingle(
                Collection<ManagedScene.ViewerEntry> viewers,
                Packet<? super ClientGamePacketListener> packet,
                boolean localized
        ) {
            int size = viewers.size();
            if (size == 0) return;
            if (size == 1) {
                var it = viewers.iterator();
                if (!it.hasNext()) return;
                ManagedScene.ViewerEntry sole = it.next();
                if (!sole.isReady()) return;
                Connection conn = (Connection) sole.connection();
                if (packets.isPlayReady(conn)) packets.writePacket(conn, packet);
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
            int size = viewers.size();
            if (size == 1) {
                var it = viewers.iterator();
                if (!it.hasNext()) return;
                ManagedScene.ViewerEntry sole = it.next();
                if (!sole.isReady()) return;
                Connection conn = (Connection) sole.connection();
                if (packets.isPlayReady(conn)) packets.sendAtomicBundle(conn, batch);
                return;
            }
            if (size == 0) return;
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

        private void fillConnections(Collection<ManagedScene.ViewerEntry> viewers, List<Connection> out) {
            for (ManagedScene.ViewerEntry entry : viewers) {
                if (!entry.isReady()) continue;
                Connection conn = (Connection) entry.connection();
                if (packets.isPlayReady(conn)) out.add(conn);
            }
        }
    }
}

package com.aether.engine.protocol;

import com.aether.core.contract.HotPath;
import com.aether.core.loop.ShardedEventLoop;
import com.aether.core.loop.ShardedEventLoopGroup;
import io.netty.util.concurrent.FastThreadLocal;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Pure NMS + Netty packet transport for high-throughput virtual entities, scenes, particles, and chunk packets.
 * Provides shard-owned frame flush coalescing, automatic 4,096-packet bundle chunking, and single-encode
 * pooled zero-copy fan-out on a single ordered Netty EventLoop channel.
 * <p>
 * Note: For player-localized chat, ActionBar, Title, BossBar, and Sound, use Paper 26.3's native Adventure
 * {@code Audience} APIs (or {@code aether-engine.text.MessageCatalog}) rather than bypassing Adventure translation.
 */
public final class PacketTransport {

    /** Vanilla protocol hard cap per {@link ClientboundBundlePacket}. */
    public static final int MAX_BUNDLE_PACKETS = 4096;

    private final ShardedEventLoopGroup loops;
    private final ProtocolIngress ingress;
    private final PreEncodedPacket preEncoder = new PreEncodedPacket();

    private final FastThreadLocal<FrameFlushBuffer> shardFrame = new FastThreadLocal<>() {
        @Override
        protected FrameFlushBuffer initialValue() {
            return new FrameFlushBuffer();
        }
    };
    private final ThreadLocal<@Nullable FrameFlushBuffer> manualFrame = new ThreadLocal<>();

    public PacketTransport(ShardedEventLoopGroup loops, ProtocolIngress ingress) {
        this.loops = Objects.requireNonNull(loops, "loops");
        this.ingress = Objects.requireNonNull(ingress, "ingress");
        this.loops.setFrameEndHook(this::flushCurrentShardFrame);
    }

    /** Flushes coalesced writes queued on the current owned {@link ShardedEventLoop.ShardThread}. */
    @HotPath
    public int flushCurrentShardFrame() {
        FrameFlushBuffer buffer = shardFrame.getIfExists();
        return buffer != null ? buffer.flushAll() : 0;
    }

    /** Executes {@code work} while coalescing all packet writes into 1 Netty flush per dirty viewer. */
    public int runInFrame(Runnable work) {
        Objects.requireNonNull(work, "work");
        if (activeFrame() != null) {
            work.run();
            return 0;
        }
        FrameFlushBuffer buffer = new FrameFlushBuffer();
        manualFrame.set(buffer);
        try {
            work.run();
        } finally {
            manualFrame.remove();
        }
        return buffer.flushAll();
    }

    /** Package-private test seam avoiding NMS {@code Connection.<clinit>} in headless unit tests. */
    interface TestSink {
        boolean isConnected();
        void send(Packet<?> packet, boolean flush);
        void flush();
    }

    /** Package-private direct Play packet write on the viewer's Netty EventLoop FIFO. */
    void writePacket(Connection conn, Packet<?> packet) {
        preEncoder.writePlayPacket(conn, packet, activeFrame());
    }

    void writePacketToSink(TestSink sink, Packet<?> packet) {
        if (!sink.isConnected()) {
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        sink.send(packet, frame == null);
        if (frame != null) {
            frame.markDirtyObject(sink);
        }
    }

    /** Package-private atomic Play bundle write with automatic 4,096-packet protocol chunking. */
    void sendAtomicBundle(Connection conn, List<Packet<? super ClientGamePacketListener>> packets) {
        int size = packets.size();
        if (size == 0 || !PreEncodedPacket.isPlayReady(conn)) {
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        if (size <= MAX_BUNDLE_PACKETS) {
            preEncoder.writePlayPacket(conn, new ClientboundBundlePacket(packets), frame);
            return;
        }
        for (int start = 0; start < size; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, size);
            ClientboundBundlePacket chunk = new ClientboundBundlePacket(packets.subList(start, end));
            preEncoder.writePlayPacket(conn, chunk, (end == size) ? frame : deferredBatch(frame, conn));
        }
    }

    void sendAtomicBundleToSink(TestSink sink, List<Packet<? super ClientGamePacketListener>> packets) {
        int size = packets.size();
        if (size == 0 || !sink.isConnected()) {
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        if (size <= MAX_BUNDLE_PACKETS) {
            sink.send(new ClientboundBundlePacket(packets), frame == null);
            if (frame != null) frame.markDirtyObject(sink);
            return;
        }
        for (int start = 0; start < size; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, size);
            boolean flushNow = (frame == null && end == size);
            sink.send(new ClientboundBundlePacket(packets.subList(start, end)), flushNow);
        }
        if (frame != null) {
            frame.markDirtyObject(sink);
        }
    }

    /** Package-private zero-copy pre-encoded broadcast for >= 2 locale-independent Play viewers. */
    void broadcastPacketInternal(
            List<Connection> targets,
            Packet<? super ClientGamePacketListener> packet
    ) {
        int count = targets.size();
        if (count == 0) {
            return;
        }
        if (count == 1) {
            writePacket(targets.get(0), packet);
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        if (preEncoder.fanOutSingle(targets, packet, frame)) {
            return;
        }
        for (int i = 0; i < count; i++) {
            preEncoder.writePlayPacket(targets.get(i), packet, frame);
        }
    }

    /** Package-private zero-copy pre-encoded atomic bundle broadcast with 4,096 chunking. */
    void broadcastAtomicBundleInternal(
            List<Connection> targets,
            List<Packet<? super ClientGamePacketListener>> packets
    ) {
        int viewerCount = targets.size();
        int packetCount = packets.size();
        if (viewerCount == 0 || packetCount == 0) {
            return;
        }
        if (viewerCount == 1) {
            sendAtomicBundle(targets.get(0), packets);
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        for (int start = 0; start < packetCount; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, packetCount);
            List<Packet<? super ClientGamePacketListener>> slice = (start == 0 && end == packetCount)
                    ? packets
                    : packets.subList(start, end);
            if (!preEncoder.fanOutBundleSlice(targets, slice, frame)) {
                ClientboundBundlePacket bundle = new ClientboundBundlePacket(slice);
                for (int i = 0; i < viewerCount; i++) {
                    preEncoder.writePlayPacket(targets.get(i), bundle, frame);
                }
            }
        }
    }

    /** Package-private connection resolution helper for sibling {@code aether-engine} subsystems. */
    @Nullable Connection resolveConnection(Player player) {
        Connection cached = ingress.connectionOf(player.getUniqueId());
        if (cached != null) {
            return cached;
        }
        return player instanceof CraftPlayer craft ? craft.getHandle().connection.connection : null;
    }

    List<Connection> collectPlayConnections(Collection<? extends Player> players) {
        List<Connection> out = new ArrayList<>(players.size());
        for (Player player : players) {
            Connection conn = resolveConnection(player);
            if (PreEncodedPacket.isPlayReady(conn)) {
                out.add(conn);
            }
        }
        return out;
    }

    private @Nullable FrameFlushBuffer activeFrame() {
        Thread current = Thread.currentThread();
        if (current instanceof ShardedEventLoop.ShardThread shard && loops.owns(shard.owner())) {
            return shardFrame.get();
        }
        return manualFrame.get();
    }

    private static PreEncodedPacket.FrameBatch deferredBatch(@Nullable FrameFlushBuffer frame, Connection conn) {
        return frame != null ? frame : ignored -> {};
    }
}

package com.aether.engine.protocol;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.CompiledPacketFrame;
import com.aether.engine.internal.HudOutput;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.session.SessionRegistry;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * NMS and Netty packet transport for virtual entities, scenes, particles, and chunk packets.
 * Provides shard-owned frame flush coalescing, automatic 4,096-packet bundle chunking, single-buffer
 * aggregated slice fan-out, reusable pre-encoded frame handles, and locale-bucketed pre-encoding.
 * <p>
 * HUD writes use Adventure components and the recipient's normal Paper encoder.
 */
@ThreadSafe
public final class PacketTransport {

    /** Vanilla protocol hard cap per {@link ClientboundBundlePacket}. */
    public static final int MAX_BUNDLE_PACKETS = 4096;
    private static final int MAX_RETAINED_SCRATCH_CAPACITY = 256;

    private final ShardedEventLoopGroup loops;
    private final ProtocolPipeline pipeline;
    private final SessionRegistry sessions;
    private final PreEncodedPacket preEncoder = new PreEncodedPacket();

    private static final class ManualFrameState {
        final FrameFlushBuffer buffer = new FrameFlushBuffer();
        int depth;
    }

    private static final class ConnectionScratch {
        final ArrayList<Connection> list = new ArrayList<>(16);
        boolean inUse;
    }

    private final FrameFlushBuffer[] shardFrames;
    private final ConnectionScratch[] shardScratch;
    private final ThreadLocal<@Nullable ManualFrameState> manualFrame = new ThreadLocal<>();
    private final ThreadLocal<ConnectionScratch> connectionScratch = ThreadLocal.withInitial(ConnectionScratch::new);
    private final NativePacketAccess nativeAccess = new NativeAccessBridge();

    public PacketTransport(ShardedEventLoopGroup loops, ProtocolPipeline pipeline) {
        this.loops = Objects.requireNonNull(loops, "loops");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.sessions = pipeline.sessions();
        this.shardFrames = new FrameFlushBuffer[loops.shardCount()];
        this.shardScratch = new ConnectionScratch[loops.shardCount()];
        for (int i = 0; i < shardFrames.length; i++) {
            shardFrames[i] = new FrameFlushBuffer();
            shardScratch[i] = new ConnectionScratch();
        }
        this.loops.setFrameEndHook(this::flushCurrentShardFrame);
        this.sessions.bindCapability(NativePacketAccess.class, this.nativeAccess);
        this.sessions.bindCapability(HudOutput.Factory.class, this::bindHud);
    }

    private @Nullable HudPacketWriter bindHud(SessionInternalAccess.PlaySession owner) {
        Connection connection = owner.playConnection();
        if (!PreEncodedPacket.isPlayReady(connection)) return null;
        return packet -> preEncoder.writePlayPacket(connection, packet, activeFrame(), owner);
    }

    public SessionRegistry sessions() {
        return sessions;
    }

    @HotPath
    private void flushCurrentShardFrame() {
        var shard = loops.currentShard();
        if (shard != null) shardFrames[shard.index()].flushAll();
    }

    /** Executes {@code work} while coalescing all packet writes into 1 Netty flush per dirty viewer. */
    public int runInFrame(Runnable work) {
        Objects.requireNonNull(work, "work");
        if (loops.currentShard() != null) {
            work.run();
            return 0;
        }
        ManualFrameState state = manualFrame.get();
        if (state == null) {
            state = new ManualFrameState();
            manualFrame.set(state);
        }
        state.depth++;
        int flushed = 0;
        try {
            work.run();
        } finally {
            state.depth--;
            if (state.depth == 0) {
                manualFrame.remove();
                flushed = state.buffer.flushAll();
            }
        }
        return flushed;
    }

    /** Package-private test seam avoiding NMS {@code Connection.<clinit>} in headless unit tests. */
    interface TestSink {
        boolean isConnected();
        void send(Packet<?> packet, boolean flush);
        void flush();
    }

    boolean writePacket(Connection conn, Packet<?> packet) {
        return preEncoder.writePlayPacket(conn, packet, activeFrame());
    }

    void writePacketToSink(TestSink sink, Packet<?> packet) {
        if (!sink.isConnected()) return;
        FrameFlushBuffer frame = activeFrame();
        sink.send(packet, frame == null);
        if (frame != null) frame.markDirtySink(sink);
    }

    void sendAtomicBundle(Connection conn, List<Packet<? super ClientGamePacketListener>> packets) {
        int size = packets.size();
        if (size == 0) return;
        FrameFlushBuffer frame = activeFrame();
        if (size <= MAX_BUNDLE_PACKETS) {
            preEncoder.writePlayPacket(conn, new ClientboundBundlePacket(packets), frame);
            return;
        }
        for (int start = 0; start < size; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, size);
            ClientboundBundlePacket chunk = new ClientboundBundlePacket(packets.subList(start, end));
            preEncoder.writePlayPacket(conn, chunk, (end == size) ? frame : deferredBatch(frame));
        }
    }

    void sendAtomicBundleToSink(TestSink sink, List<Packet<? super ClientGamePacketListener>> packets) {
        int size = packets.size();
        if (size == 0 || !sink.isConnected()) return;
        FrameFlushBuffer frame = activeFrame();
        if (size <= MAX_BUNDLE_PACKETS) {
            sink.send(new ClientboundBundlePacket(packets), frame == null);
            if (frame != null) frame.markDirtySink(sink);
            return;
        }
        for (int start = 0; start < size; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, size);
            sink.send(new ClientboundBundlePacket(packets.subList(start, end)), frame == null && end == size);
        }
        if (frame != null) frame.markDirtySink(sink);
    }

    void broadcastPacketInternal(List<Connection> targets, Packet<? super ClientGamePacketListener> packet) {
        int count = targets.size();
        if (count == 0) return;
        if (count == 1) {
            writePacket(targets.get(0), packet);
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        if (preEncoder.fanOutSingle(targets, packet, frame)) return;
        for (int i = 0; i < count; i++) preEncoder.writePlayPacket(targets.get(i), packet, frame);
    }

    void broadcastPacketBatchInternal(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets) {
        int count = targets.size();
        if (count == 0 || packets.isEmpty()) return;
        FrameFlushBuffer frame = activeFrame();
        if (count == 1 && packets.size() < 4) {
            preEncoder.writePacketBatch(targets.get(0), packets, frame);
            return;
        }
        if (preEncoder.fanOutPacketBatch(targets, packets, frame)) return;
        for (int t = 0; t < count; t++) preEncoder.writePacketBatch(targets.get(t), packets, frame);
    }

    void broadcastAtomicBundleInternal(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets) {
        int viewerCount = targets.size();
        int packetCount = packets.size();
        if (viewerCount == 0 || packetCount == 0) return;
        if (viewerCount == 1) {
            sendAtomicBundle(targets.get(0), packets);
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        for (int start = 0; start < packetCount; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, packetCount);
            List<Packet<? super ClientGamePacketListener>> slice = (start == 0 && end == packetCount)
                    ? packets : packets.subList(start, end);
            if (!preEncoder.fanOutBundleSlice(targets, slice, frame)) {
                ClientboundBundlePacket bundle = new ClientboundBundlePacket(slice);
                for (int i = 0; i < viewerCount; i++) preEncoder.writePlayPacket(targets.get(i), bundle, frame);
            }
        }
    }

    void broadcastLocalizedPacketInternal(List<Connection> targets, Packet<? super ClientGamePacketListener> packet) {
        int count = targets.size();
        if (count == 0) return;
        if (count == 1) {
            writePacket(targets.get(0), packet);
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        if (preEncoder.fanOutLocalizedSingle(targets, packet, frame, c -> preEncoder.writePlayPacket(c, packet, frame))) {
            return;
        }
        for (int i = 0; i < count; i++) preEncoder.writePlayPacket(targets.get(i), packet, frame);
    }

    void broadcastLocalizedBundleInternal(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets) {
        int viewerCount = targets.size();
        int packetCount = packets.size();
        if (viewerCount == 0 || packetCount == 0) return;
        if (viewerCount == 1) {
            sendAtomicBundle(targets.get(0), packets);
            return;
        }
        FrameFlushBuffer frame = activeFrame();
        for (int start = 0; start < packetCount; start += MAX_BUNDLE_PACKETS) {
            int end = Math.min(start + MAX_BUNDLE_PACKETS, packetCount);
            List<Packet<? super ClientGamePacketListener>> slice = (start == 0 && end == packetCount)
                    ? packets : packets.subList(start, end);
            if (!preEncoder.fanOutLocalizedBundleSlice(targets, slice, frame, c -> sendAtomicBundle(c, slice))) {
                ClientboundBundlePacket bundle = new ClientboundBundlePacket(slice);
                for (int i = 0; i < viewerCount; i++) preEncoder.writePlayPacket(targets.get(i), bundle, frame);
            }
        }
    }

    private ConnectionScratch currentScratch() {
        var shard = loops.currentShard();
        return shard == null ? connectionScratch.get() : shardScratch[shard.index()];
    }

    List<Connection> borrowConnectionScratch() {
        ConnectionScratch scratch = currentScratch();
        if (!scratch.inUse) {
            scratch.inUse = true;
            scratch.list.clear();
            return scratch.list;
        }
        return new ArrayList<>(8);
    }

    void releaseConnectionScratch(List<Connection> borrowed) {
        ConnectionScratch scratch = currentScratch();
        if (borrowed == scratch.list) {
            boolean oversized = scratch.list.size() > MAX_RETAINED_SCRATCH_CAPACITY;
            scratch.list.clear();
            if (oversized) scratch.list.trimToSize();
            scratch.inUse = false;
        }
    }

    @Nullable Connection resolveConnection(Player player) {
        Connection cached = pipeline.connectionOf(player.getUniqueId());
        if (cached != null) return cached;
        return player instanceof CraftPlayer craft ? craft.getHandle().connection.connection : null;
    }

    private @Nullable FrameFlushBuffer activeFrame() {
        var shard = loops.currentShard();
        if (shard != null) return shardFrames[shard.index()];
        ManualFrameState state = manualFrame.get();
        return (state != null && state.depth > 0) ? state.buffer : null;
    }

    private static PreEncodedPacket.FrameBatch deferredBatch(@Nullable FrameFlushBuffer frame) {
        return frame != null ? frame : ignored -> {};
    }

    private final class NativeAccessBridge implements NativePacketAccess {
        @Override public boolean writePacket(Connection c, Packet<?> p) { return PacketTransport.this.writePacket(c, p); }
        @Override public void sendAtomicBundle(Connection c, List<Packet<? super ClientGamePacketListener>> p) { PacketTransport.this.sendAtomicBundle(c, p); }
        @Override public void broadcastPacket(List<Connection> t, Packet<? super ClientGamePacketListener> p) { PacketTransport.this.broadcastPacketInternal(t, p); }
        @Override public void broadcastPacketBatch(List<Connection> t, List<Packet<? super ClientGamePacketListener>> p) { PacketTransport.this.broadcastPacketBatchInternal(t, p); }
        @Override public void broadcastAtomicBundle(List<Connection> t, List<Packet<? super ClientGamePacketListener>> p) { PacketTransport.this.broadcastAtomicBundleInternal(t, p); }
        @Override public void broadcastLocalizedPacket(List<Connection> t, Packet<? super ClientGamePacketListener> p) { PacketTransport.this.broadcastLocalizedPacketInternal(t, p); }
        @Override public void broadcastLocalizedBundle(List<Connection> t, List<Packet<? super ClientGamePacketListener>> p) { PacketTransport.this.broadcastLocalizedBundleInternal(t, p); }
        @Override public @Nullable CompiledPacketFrame preEncodeBatch(List<Packet<? super ClientGamePacketListener>> p, boolean b) { return preEncoder.preEncodeBatch(p, b); }
        @Override public boolean broadcastCompiled(List<Connection> t, CompiledPacketFrame f) { return preEncoder.broadcastCompiled(t, f, activeFrame()); }
        @Override public List<Connection> borrowConnectionScratch() { return PacketTransport.this.borrowConnectionScratch(); }
        @Override public void releaseConnectionScratch(List<Connection> s) { PacketTransport.this.releaseConnectionScratch(s); }
        @Override public void executeOnShard(long key, Runnable task) { loops.executeFor(key, task); }
        @Override public boolean isOnEngineShard() { return loops.currentShard() != null; }
        @Override public @Nullable Connection resolveConnection(Player p) { return PacketTransport.this.resolveConnection(p); }
        @Override public boolean isPlayReady(@Nullable Connection c) { return PreEncodedPacket.isPlayReady(c); }
    }
}

package com.aether.engine.protocol;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.network.Connection;

/**
 * Package-private per-thread dirty-connection coalescer ensuring at most 1 Netty flush per viewer per frame.
 */
final class FrameFlushBuffer implements PreEncodedPacket.FrameBatch {

    private final ReferenceOpenHashSet<Object> dirty = new ReferenceOpenHashSet<>(16);

    @Override
    public void markDirty(Connection connection) {
        dirty.add(connection);
    }

    void markDirtySink(PacketTransport.TestSink sink) {
        dirty.add(sink);
    }

    int flushAll() {
        int count = dirty.size();
        if (count == 0) {
            return 0;
        }
        EventLoopFanOutBatcher.flushMixed(dirty, EncodedPacketFrame.CONNECTION_OPS);
        dirty.clear();
        return count;
    }
}

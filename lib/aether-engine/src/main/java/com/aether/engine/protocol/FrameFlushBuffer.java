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

    void markDirtyObject(Object target) {
        dirty.add(target);
    }

    int flushAll() {
        int count = dirty.size();
        if (count == 0) {
            return 0;
        }
        for (Object entry : dirty) {
            if (entry instanceof Connection conn) {
                if (conn.isConnected()) conn.flushChannel();
            } else if (entry instanceof PacketTransport.TestSink sink) {
                if (sink.isConnected()) sink.flush();
            }
        }
        dirty.clear();
        return count;
    }
}

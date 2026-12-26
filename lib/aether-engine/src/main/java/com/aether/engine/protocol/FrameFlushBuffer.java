package com.aether.engine.protocol;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.network.Connection;

/**
 * Dirty connections for one logical shard or one explicit frame, flushed once per viewer.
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
        try {
            EventLoopFanOutBatcher.flushMixed(dirty, EncodedPacketFrame.CONNECTION_OPS);
            return count;
        } finally {
            dirty.clear();
        }
    }
}

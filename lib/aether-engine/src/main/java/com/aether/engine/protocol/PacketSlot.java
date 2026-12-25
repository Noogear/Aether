package com.aether.engine.protocol;

import org.jspecify.annotations.Nullable;

/**
 * Cached dispatch slot for a single packet {@link Class}, keyed by table revision.
 */
final class PacketSlot {

    static final PacketSlot EMPTY = new PacketSlot(0, false, null, null, null);

    private final int version;
    private final boolean bundle;
    private final PacketHook @Nullable [] inbound;
    private final PacketHook @Nullable [] outboundTransform;
    private final PacketHook @Nullable [] outboundObserve;

    PacketSlot(
            int version,
            boolean bundle,
            PacketHook @Nullable [] inbound,
            PacketHook @Nullable [] outboundTransform,
            PacketHook @Nullable [] outboundObserve
    ) {
        this.version = version;
        this.bundle = bundle;
        this.inbound = inbound;
        this.outboundTransform = outboundTransform;
        this.outboundObserve = outboundObserve;
    }

    int version() {
        return version;
    }

    boolean isBundle() {
        return bundle;
    }

    PacketHook @Nullable [] inbound() {
        return inbound;
    }

    PacketHook @Nullable [] outboundTransform() {
        return outboundTransform;
    }

    PacketHook @Nullable [] outboundObserve() {
        return outboundObserve;
    }

    boolean hasOutbound() {
        return outboundTransform != null || outboundObserve != null;
    }
}

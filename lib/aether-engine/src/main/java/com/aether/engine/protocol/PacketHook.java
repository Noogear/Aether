package com.aether.engine.protocol;

/**
 * Package-private packet interception hook executed by {@link ProtocolDuplexHandler}.
 */
interface PacketHook {

    /** Pipeline execution stage for a registered hook. */
    enum Phase {
        INBOUND,
        OUTBOUND_TRANSFORM,
        OUTBOUND_OBSERVE
    }

    Phase phase();

    /** Lower priority executes first within the same phase. */
    default int priority() {
        return 0;
    }

    void handle(PacketContext ctx);

    /** Invoked once after all sub-packets inside a {@code ClientboundBundlePacket} are processed. */
    default void onBundleComplete(PacketContext ctx) {}
}

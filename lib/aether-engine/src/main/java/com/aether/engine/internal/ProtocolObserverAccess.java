package com.aether.engine.internal;

import org.jspecify.annotations.Nullable;

/**
 * Engine-internal capability interface attaching a {@link PlayerPacketObserver} to
 * {@code ProtocolPipeline}.
 */
public interface ProtocolObserverAccess {

    void setPacketObserver(@Nullable PlayerPacketObserver observer);
}

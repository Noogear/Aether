package com.aether.engine.internal;

/**
 * Engine-internal handle to a reusable, pre-encoded Play packet or multi-packet batch backed by a
 * single pooled Netty buffer. Safe to broadcast concurrently and close idempotently via lock-free
 * reference counting; never exposed in public {@code aether-engine} APIs.
 */
public interface CompiledPacketFrame extends AutoCloseable {

    int packetCount();

    boolean isBundled();

    boolean isClosed();

    @Override
    void close();
}

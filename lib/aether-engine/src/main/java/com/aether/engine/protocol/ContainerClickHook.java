package com.aether.engine.protocol;

import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;

/**
 * Inbound hook recording container click 15-bit state IDs into the session's lock-free ring buffer.
 */
final class ContainerClickHook implements PacketHook {

    static final ContainerClickHook INSTANCE = new ContainerClickHook();

    private ContainerClickHook() {}

    @Override
    public Phase phase() {
        return Phase.INBOUND;
    }

    @Override
    public void handle(PacketContext ctx) {
        ServerboundContainerClickPacket click = (ServerboundContainerClickPacket) ctx.packet();
        ctx.clickRing().record(click.containerId(), click.slotNum(), click.buttonNum(), click.stateId());
    }
}

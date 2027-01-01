package com.aether.engine.protocol;

import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Collections;
import java.util.UUID;

/** Real game packet workload shared by engine tests and the isolated performance harness. */
public final class ItemPacketFixture {
    private final UUID viewer = UUID.randomUUID(), world = UUID.randomUUID();
    private final ItemPacketOverlayService idle = new ItemPacketOverlayService();
    private final ItemPacketOverlayService active = new ItemPacketOverlayService();
    private final ClientboundContainerSetSlotPacket slot;
    private final ClientboundContainerSetContentPacket content;
    private final ServerboundSetCreativeModeSlotPacket creative;

    public ItemPacketFixture() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var item = new ItemStack(net.minecraft.core.Holder.direct(Items.STONE), 1, net.minecraft.core.component.DataComponentPatch.EMPTY);
        slot = new ClientboundContainerSetSlotPacket(0, 4, 6, item);
        content = new ClientboundContainerSetContentPacket(0, 4, Collections.nCopies(46, item), ItemStack.EMPTY);
        active.project((player, dimension, locale, id, amount, plain) -> "15 coins");
        var copy = (ClientboundContainerSetSlotPacket) single();
        creative = new ServerboundSetCreativeModeSlotPacket(6, copy.getItem());
    }

    public Object disabled() { return idle.subscribed() ? idle.outbound(viewer, world, java.util.Locale.US, content) : content; }
    public Object single() { return active.outbound(viewer, world, java.util.Locale.US, slot); }
    public Object full() { return active.outbound(viewer, world, java.util.Locale.US, content); }
    public Object strip() { return ItemPacketOverlayService.clean(creative); }
}

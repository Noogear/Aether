package com.aether.engine.protocol;

import io.netty.buffer.Unpooled;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class ItemPacketOverlayTest {
    @Test void nativeLoreCodecPreservesMarkerAndCreativeReturnRemovesOnlyTheProjection() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var overlay = new ItemPacketOverlayService();
        var viewer = UUID.randomUUID();
        var original = new ItemStack(Holder.direct(Items.STONE), 1, DataComponentPatch.EMPTY);
        var slot = new ClientboundContainerSetSlotPacket(0, 1, 5, original);
        var registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registry);
        try (var binding = overlay.project((id, world, locale, type, count, plain) -> plain ? "15 coins" : null)) {
            var decorated = (ClientboundContainerSetSlotPacket) overlay.outbound(viewer, null, java.util.Locale.US, slot);
            // Paper's whole-item sanitizer requires a running server. Exercise the native lore wire format.
            var codec = ItemLore.STREAM_CODEC;
            codec.encode(buf, decorated.getItem().get(DataComponents.LORE));
            var decoded = original.copy();
            decoded.set(DataComponents.LORE, codec.decode(buf));
            assertEquals(5, decorated.getSlot());
            assertEquals("15 coins", decoded.get(DataComponents.LORE).lines().getFirst().getString());
            var reply = new ServerboundSetCreativeModeSlotPacket(5, decoded);
            assertTrue(ItemStack.isSameItemSameComponents(original, ItemPacketOverlayService.clean(reply).itemStack()));
            assertTrue(ItemStack.isSameItemSameComponents(original, slot.getItem()));
        } finally {
            buf.release();
        }
    }

    @Test void originalLoreIsolatedAcrossViewersWorldChangesAndCreativeReturn() {
        var fixture = new ItemPacketFixture();
        assertSame(fixture.disabled(), fixture.disabled());
        assertNotSame(fixture.disabled(), fixture.full());
        var overlays = new ItemPacketOverlayService();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), world = UUID.randomUUID();
        var item = new ItemStack(Holder.direct(Items.STONE), 1, DataComponentPatch.EMPTY);
        var source = new ItemLore(List.of(Component.literal("handcrafted")));
        item.set(DataComponents.LORE, source);
        var packet = new ClientboundContainerSetSlotPacket(0, 2, 6, item);
        var binding = overlays.project((viewer, dimension, locale, id, amount, plain) ->
                world.equals(dimension) ? viewer.toString() + locale : null);
        var one = (ClientboundContainerSetSlotPacket) overlays.outbound(a, world, java.util.Locale.US, packet);
        var two = (ClientboundContainerSetSlotPacket) overlays.outbound(b, world, java.util.Locale.US, packet);
        var switched = (ClientboundContainerSetSlotPacket) overlays.outbound(a, world, java.util.Locale.CHINA, packet);
        assertNotEquals(one.getItem().get(DataComponents.LORE), switched.getItem().get(DataComponents.LORE));
        assertNotSame(packet.getItem(), one.getItem());
        assertNotSame(one.getItem(), two.getItem());
        assertEquals(2, one.getItem().get(DataComponents.LORE).lines().size());
        assertNotEquals(one.getItem().get(DataComponents.LORE), two.getItem().get(DataComponents.LORE));
        assertEquals(source, packet.getItem().get(DataComponents.LORE));
        assertSame(packet, overlays.outbound(a, UUID.randomUUID(), java.util.Locale.US, packet));
        item.set(DataComponents.LORE, ItemLore.EMPTY);
        var empty = new ClientboundContainerSetSlotPacket(0, 2, 6, item);
        var decorated = (ClientboundContainerSetSlotPacket) overlays.outbound(a, world, java.util.Locale.US, empty);
        assertEquals(ItemLore.EMPTY, empty.getItem().get(DataComponents.LORE));
        var returned = ItemPacketOverlayService.clean(new ServerboundSetCreativeModeSlotPacket(6, decorated.getItem()));
        assertTrue(ItemStack.isSameItemSameComponents(empty.getItem(), returned.itemStack()));
        binding.close();
        assertSame(packet, overlays.outbound(a, world, java.util.Locale.US, packet));
        var reply = new ServerboundSetCreativeModeSlotPacket(6, one.getItem());
        var restored = ItemPacketOverlayService.clean(reply);
        assertTrue(ItemStack.isSameItemSameComponents(packet.getItem(), restored.itemStack()));
        assertSame(restored, ItemPacketOverlayService.clean(restored));
        var extra = Component.literal("added");
        var repeated = one.getItem().copy();
        var lines = repeated.get(DataComponents.LORE).lines();
        repeated.set(DataComponents.LORE, new ItemLore(List.of(lines.getFirst(), lines.getLast(), extra, lines.getLast())));
        var cleaned = ItemPacketOverlayService.clean(new ServerboundSetCreativeModeSlotPacket(6, repeated));
        assertEquals(List.of(lines.getFirst(), extra), cleaned.itemStack().get(DataComponents.LORE).lines());
        assertEquals(4, repeated.get(DataComponents.LORE).lines().size());
        var plain = ((ServerboundSetCreativeModeSlotPacket) fixture.strip()).itemStack();
        assertTrue(ItemStack.isSameItemSameComponents(new ItemStack(Holder.direct(Items.STONE), 1, DataComponentPatch.EMPTY), plain));
    }
}

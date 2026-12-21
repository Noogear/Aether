package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.ContainerClickRing;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.text.Component;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Package-private protocol synchronization helpers for {@link NativeContainerMenu}:
 * atomic {@link ClientboundBundlePacket} title updates with {@code remoteSlots}/{@code lastSlots}
 * reconciliation, minimal-bandwidth anti-ghost sync, and Netty {@link ContainerClickRing} lookup.
 */
@TickThreadOnly
final class NativeMenuSync {

    static final int OFFHAND_SWAP_BUTTON = 40;

    private NativeMenuSync() {}

    static @Nullable ContainerClickRing resolveClickRing(net.minecraft.world.entity.player.Player nmsViewer) {
        if (!(nmsViewer instanceof ServerPlayer sp) || sp.connection == null) return null;
        var conn = sp.connection.connection;
        if (conn == null || conn.channel == null) return null;
        return conn.channel.attr(ContainerClickRing.CHANNEL_KEY).get();
    }

    /** Sends atomic OpenScreen + ContainerSetContent while synchronizing AbstractContainerMenu caches. */
    static void sendAtomicTitleUpdate(
            AbstractContainerMenu menu,
            net.minecraft.world.entity.player.Player nmsViewer,
            Component newTitle
    ) {
        if (!(nmsViewer instanceof ServerPlayer sp)) return;
        net.minecraft.network.chat.Component vanillaTitle = PaperAdventure.asVanilla(newTitle);
        menu.setTitle(vanillaTitle);
        List<ItemStack> items = menu.getItems();
        for (int i = 0, n = items.size(); i < n; i++) {
            ItemStack item = items.get(i);
            menu.lastSlots.set(i, item.copy());
            menu.setRemoteSlot(i, item);
        }
        sp.connection.send(new ClientboundBundlePacket(List.of(
                new ClientboundOpenScreenPacket(menu.containerId, menu.getType(), vanillaTitle),
                new ClientboundContainerSetContentPacket(menu.containerId, menu.incrementStateId(), items, menu.getCarried())
        )));
    }

    static void syncBlockedInteraction(
            AbstractContainerMenu menu,
            Container topContainer,
            Container playerInventory,
            int topSize,
            int slotId,
            int button,
            ContainerInput input
    ) {
        if (input == ContainerInput.QUICK_CRAFT || input == ContainerInput.PICKUP_ALL || input == ContainerInput.CLONE) {
            menu.sendAllDataToRemote();
            return;
        }
        if (input == ContainerInput.SWAP) {
            if (button == OFFHAND_SWAP_BUTTON) menu.forceHeldSlotAndArmor(InteractionHand.OFF_HAND);
            else if (button >= 0 && button <= 8) menu.forceSlot(playerInventory, button);
        }
        if (slotId >= 0 && slotId < topSize) {
            menu.forceSlot(topContainer, slotId);
        } else if (slotId >= topSize && slotId < menu.slots.size()) {
            Slot target = menu.slots.get(slotId);
            menu.forceSlot(target.container, target.getContainerSlot());
        }
        menu.broadcastCarriedItem();
        menu.broadcastChanges();
    }

    static void restorePlayerInventoryView(net.minecraft.world.entity.player.Player nmsViewer) {
        if (nmsViewer instanceof ServerPlayer sp) {
            sp.inventoryMenu.sendAllDataToRemote();
        }
    }
}

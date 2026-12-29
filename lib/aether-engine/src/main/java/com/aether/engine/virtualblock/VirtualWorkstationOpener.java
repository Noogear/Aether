package com.aether.engine.virtualblock;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.text.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CartographyTableMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.LoomMenu;
import net.minecraft.world.inventory.SmithingMenu;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.function.BooleanSupplier;

/**
 * Opens native vanilla workstation menus against a virtual block coordinate, overriding
 * {@code stillValid} so underlying server-side bedrock never closes the player's UI.
 */
@TickThreadOnly
final class VirtualWorkstationOpener {

    private VirtualWorkstationOpener() {}

    static void open(
            Player player, World world, int x, int y, int z,
            VirtualWorkstationKind kind, Component title, BooleanSupplier stageStillValid
    ) {
        ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
        ServerLevel level = ((CraftWorld) world).getHandle();
        TickThread.ensureTickThread(nmsPlayer, "Cannot open virtual workstation off entity tick thread");
        BlockPos pos = new BlockPos(x, y, z);
        ContainerLevelAccess access = ContainerLevelAccess.create(level, pos);
        BooleanSupplier valid = () -> nmsPlayer.level() == level
                && nmsPlayer.isWithinBlockInteractionRange(pos, 1.0D)
                && stageStillValid.getAsBoolean();
        nmsPlayer.openMenu(new SimpleMenuProvider(
                (syncId, inv, p) -> createMenu(kind, syncId, inv, access, valid),
                PaperAdventure.asVanilla(title)
        ));
    }

    private static AbstractContainerMenu createMenu(
            VirtualWorkstationKind kind, int syncId, Inventory inv,
            ContainerLevelAccess access, BooleanSupplier valid
    ) {
        return switch (kind) {
            case CRAFTING_TABLE -> new CraftingMenu(syncId, inv, access) {
                @Override public boolean stillValid(net.minecraft.world.entity.player.Player p) {
                    return valid.getAsBoolean();
                }
            };
            case LOOM -> new LoomMenu(syncId, inv, access) {
                @Override public boolean stillValid(net.minecraft.world.entity.player.Player p) {
                    return valid.getAsBoolean();
                }
            };
            case SMITHING_TABLE -> new SmithingMenu(syncId, inv, access) {
                @Override public boolean stillValid(net.minecraft.world.entity.player.Player p) {
                    return valid.getAsBoolean();
                }
            };
            case CARTOGRAPHY_TABLE -> new CartographyTableMenu(syncId, inv, access) {
                @Override public boolean stillValid(net.minecraft.world.entity.player.Player p) {
                    return valid.getAsBoolean();
                }
            };
        };
    }
}

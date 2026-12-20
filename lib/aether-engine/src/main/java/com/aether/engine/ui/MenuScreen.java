package com.aether.engine.ui;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.text.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Declarative zero-SparrowUI, zero-NMS-leak chest menu builder backed directly by NMS {@link NativeContainerMenu}.
 */
public final class MenuScreen {

    private final int rows;
    private final Component title;
    private final @Nullable ItemStack[] items;
    private final @Nullable Consumer<MenuClick>[] handlers;
    private @Nullable Consumer<Player> closeHandler;
    private boolean allowPlayerInventory;

    @SuppressWarnings("unchecked")
    private MenuScreen(int rows, Component title) {
        if (rows < 1 || rows > 6) {
            throw new IllegalArgumentException("Menu rows must be 1..6: " + rows);
        }
        this.rows = rows;
        this.title = Objects.requireNonNull(title, "title");
        int size = rows * 9;
        this.items = new ItemStack[size];
        this.handlers = (Consumer<MenuClick>[]) new Consumer<?>[size];
    }

    public static MenuScreen create(int rows, Component title) {
        return new MenuScreen(rows, title);
    }

    public int rows() {
        return rows;
    }

    public int size() {
        return rows * 9;
    }

    public MenuScreen slot(int index, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
        checkSlot(index);
        items[index] = item;
        handlers[index] = onClick;
        return this;
    }

    public MenuScreen item(int index, @Nullable ItemStack item) {
        return slot(index, item, null);
    }

    public MenuScreen fillBorder(ItemStack filler) {
        Objects.requireNonNull(filler, "filler");
        int total = size();
        for (int i = 0; i < total; i++) {
            int row = i / 9;
            int col = i % 9;
            if (row == 0 || row == rows - 1 || col == 0 || col == 8) {
                if (items[i] == null) {
                    items[i] = filler;
                }
            }
        }
        return this;
    }

    public MenuScreen allowPlayerInventory(boolean allowed) {
        this.allowPlayerInventory = allowed;
        return this;
    }

    public MenuScreen onClose(@Nullable Consumer<Player> onClose) {
        this.closeHandler = onClose;
        return this;
    }

    /** Opens this native container menu directly via {@code ServerPlayer#openMenu} and returns its live session. */
    @TickThreadOnly
    public @Nullable MenuSession open(Player player) {
        Objects.requireNonNull(player, "player");
        ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
        TickThread.ensureTickThread(nmsPlayer, "Cannot open MenuScreen off entity tick thread");
        @Nullable ItemStack[] itemSnapshot = items.clone();
        @Nullable Consumer<MenuClick>[] handlerSnapshot = handlers.clone();
        AtomicReference<@Nullable NativeContainerMenu> created = new AtomicReference<>();

        nmsPlayer.openMenu(new SimpleMenuProvider(
                (syncId, inv, p) -> {
                    NativeContainerMenu menu = new NativeContainerMenu(
                            syncId, inv, rows, itemSnapshot, handlerSnapshot, closeHandler, allowPlayerInventory
                    );
                    created.set(menu);
                    return menu;
                },
                PaperAdventure.asVanilla(title)
        ));
        return created.get();
    }

    private void checkSlot(int index) {
        if (index < 0 || index >= size()) {
            throw new IndexOutOfBoundsException("Slot " + index + " out of bounds for size " + size());
        }
    }
}

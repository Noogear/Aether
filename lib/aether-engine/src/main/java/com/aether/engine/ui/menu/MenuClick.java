package com.aether.engine.ui.menu;

import org.bukkit.entity.Player;

import java.util.Objects;

/**
 * Immutable click event dispatched directly from NMS {@code AbstractContainerMenu#clicked}
 * without Bukkit {@code InventoryClickEvent} overhead or NMS type leakage.
 */
public record MenuClick(
        Player viewer,
        MenuSession session,
        int slot,
        Action action,
        int hotbarButton,
        boolean topInventory
) {
    /** Normalized click action reported by the native menu click handler. */
    public enum Action {
        LEFT, RIGHT, SHIFT_LEFT, SHIFT_RIGHT, MIDDLE, HOTBAR_SWAP, DROP, DOUBLE_CLICK, OTHER
    }

    public MenuClick {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(action, "action");
    }

    public boolean isShiftClick() {
        return action == Action.SHIFT_LEFT || action == Action.SHIFT_RIGHT;
    }
}

package com.aether.engine.ui;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/** Live handle for an open native container menu supporting partial dirty-slot updates. */
public interface MenuSession {

    Player viewer();

    int size();

    void updateSlot(int slot, @Nullable ItemStack item);

    void clearSlot(int slot);

    void broadcastChanges();

    void close();
}

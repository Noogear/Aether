package com.aether.compat.craftengine;

import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionService;
import net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine;
import net.momirealms.craftengine.libraries.antigrieflib.AntiGriefCompatibility;
import net.momirealms.craftengine.libraries.antigrieflib.Flag;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Detachable CraftEngine {@link AntiGriefCompatibility} adapter delegating read-only checks
 * to {@link ProtectionService} and {@link ManagedBlockService}. Because CraftEngine exposes no
 * unregister API, closing the registration clears the delegate reference so checks pass through.
 */
final class AetherAntiGriefAdapter implements AntiGriefCompatibility {

    @FunctionalInterface
    interface GuardDelegate {
        boolean allow(Player player, Location location, ProtectionAction action);
    }

    private final Plugin hostPlugin;
    private final AtomicReference<@Nullable GuardDelegate> delegate;

    AetherAntiGriefAdapter(Plugin hostPlugin, ProtectionService protection, ManagedBreakChecker managedChecker) {
        this(hostPlugin, (player, location, action) -> allowReadOnly(protection, managedChecker, player, location, action));
    }

    AetherAntiGriefAdapter(Plugin hostPlugin, GuardDelegate delegate) {
        this.hostPlugin = Objects.requireNonNull(hostPlugin, "hostPlugin");
        this.delegate = new AtomicReference<>(Objects.requireNonNull(delegate, "delegate"));
    }

    static ResourceScope.Registration install(
            Plugin hostPlugin, ProtectionService protection, ManagedBlockService managedBlocks
    ) {
        AetherAntiGriefAdapter adapter = new AetherAntiGriefAdapter(
                hostPlugin, protection, ManagedBreakChecker.from(managedBlocks)
        );
        BukkitCraftEngine.instance().registerProtectionProvider(adapter);
        return adapter::detach;
    }

    private static boolean allowReadOnly(
            ProtectionService protection,
            ManagedBreakChecker managedChecker,
            Player player,
            Location location,
            ProtectionAction action
    ) {
        if (action == ProtectionAction.CUSTOM_BLOCK_BREAK && !managedChecker.allowBreak(player, location)) {
            return false;
        }
        return protection.evaluateProviders(player, location, action).allowed();
    }

    void detach() {
        delegate.set(null);
    }

    @Override
    public void init() {}

    @Override
    public Plugin plugin() {
        return hostPlugin;
    }

    @Override
    public String id() {
        return "AetherLib";
    }

    @Override
    public <T> boolean test(Player player, Flag<T> flag, T target) {
        GuardDelegate active = delegate.get();
        if (active == null || player == null || flag == null || target == null) {
            return true;
        }
        if (target instanceof Location location) {
            ProtectionAction action = mapLocationFlag(flag);
            return action == null || active.allow(player, location, action);
        }
        if (target instanceof Entity entity) {
            ProtectionAction action = mapEntityFlag(flag);
            return action == null || active.allow(player, entity.getLocation(), action);
        }
        return true;
    }

    private static @Nullable ProtectionAction mapLocationFlag(Flag<?> flag) {
        if (flag == Flag.PLACE) return ProtectionAction.CUSTOM_BLOCK_PLACE;
        if (flag == Flag.BREAK) return ProtectionAction.CUSTOM_BLOCK_BREAK;
        if (flag == Flag.OPEN_CONTAINER) return ProtectionAction.OPEN_CONTAINER;
        if (flag == Flag.INTERACT
                || flag == Flag.OPEN_DOOR
                || flag == Flag.USE_BUTTON
                || flag == Flag.USE_PRESSURE_PLATE) {
            return ProtectionAction.INTERACT;
        }
        return null;
    }

    private static @Nullable ProtectionAction mapEntityFlag(Flag<?> flag) {
        if (flag == Flag.INTERACT_ENTITY) return ProtectionAction.FURNITURE_INTERACT;
        if (flag == Flag.DAMAGE_ENTITY) return ProtectionAction.FURNITURE_BREAK;
        return null;
    }
}

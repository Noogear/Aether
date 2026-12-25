package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.minecraft.network.Connection;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;

/**
 * Isolates {@code CraftPlayer} lookups so pure-Paper test classpaths can exercise
 * {@link SessionRegistry} and {@link AetherSession} without loading server internals.
 */
@ThreadSafe
final class NativeSessionBridge {

    private static final boolean AVAILABLE = detectCraftPlayer();

    private NativeSessionBridge() {}

    static @Nullable Connection connectionOf(Player player) {
        return AVAILABLE ? Impl.connectionOf(player) : null;
    }

    static @Nullable UUID worldIdOf(Player player) {
        if (AVAILABLE) {
            UUID nativeId = Impl.worldIdOf(player);
            if (nativeId != null) {
                return nativeId;
            }
        }
        return safeBukkitWorldId(player);
    }

    static @Nullable Locale localeOf(Player player) {
        return AVAILABLE ? Impl.localeOf(player) : null;
    }

    private static @Nullable UUID safeBukkitWorldId(Player player) {
        try {
            World world = player.getWorld();
            return world != null ? world.getUID() : null;
        } catch (UnsupportedOperationException ignored) {
            return null;
        }
    }

    private static boolean detectCraftPlayer() {
        try {
            return Impl.available();
        } catch (LinkageError ignored) {
            return false;
        }
    }

    private static final class Impl {
        private Impl() {}

        static boolean available() {
            return CraftPlayer.class != null;
        }

        static @Nullable Connection connectionOf(Player player) {
            return player instanceof CraftPlayer craft ? craft.getHandle().connection.connection : null;
        }

        static @Nullable UUID worldIdOf(Player player) {
            return player instanceof CraftPlayer craft ? craft.getHandle().level().uuid : null;
        }

        static @Nullable Locale localeOf(Player player) {
            return player instanceof CraftPlayer ? player.locale() : null;
        }
    }
}

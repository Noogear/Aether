package com.aether.engine.session;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Subscriber receiving unified join, world-switch, and disconnect callbacks from {@link SessionRegistry}.
 */
@ThreadSafe
public interface SessionListener {

    default void onJoin(AetherSession session, Player player) {}

    default void onWorldSwitch(AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId) {}

    default void onQuit(AetherSession session) {}
}

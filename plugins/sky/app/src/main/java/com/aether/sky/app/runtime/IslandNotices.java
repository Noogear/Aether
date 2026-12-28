package com.aether.sky.app.runtime;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.sky.api.Island;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.island.IslandData;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.entity.Player;

import java.time.Duration;

final class IslandNotices {
    private static final Key HUD = Key.key("aethersky", "presence");

    private IslandNotices() {}

    static void enter(SkyRuntime sky, HudArbitrator hud, Player player, IslandData data) {
        var config = sky.config.feedback();
        if (config.enter() == SkyConfig.Notice.NONE) return;
        var description = SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, data.meta().get("welcome"));
        show(player, hud, config, config.enter(), data.view().displayName(), description);
    }

    static void leave(SkyRuntime sky, HudArbitrator hud, Player player, Island island) {
        var config = sky.config.feedback();
        if (config.leave() == SkyConfig.Notice.NONE) return;
        show(player, hud, config, config.leave(), sky.message("island-left", island.displayName()), Component.empty());
    }

    private static void show(Player player, HudArbitrator hud, SkyConfig.Feedback config, SkyConfig.Notice mode,
                             Component title, Component detail) {
        switch (mode) {
            case NONE -> { }
            case CHAT -> player.sendMessage(title.appendSpace().append(detail));
            case ACTION_BAR -> hud.setActionBar(player, HUD, 55, title.appendSpace().append(detail), config.stay());
            case TITLE -> player.showTitle(Title.title(title, detail, Title.Times.times(
                    Duration.ofMillis(config.fadeIn()), Duration.ofMillis(config.stay()), Duration.ofMillis(config.fadeOut()))));
        }
    }
}

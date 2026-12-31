package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockRoutes;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.Settings;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MilestoneSpec;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

final class OneBlockFeedback {
    private static final Key PROGRESS_KEY = Key.key("oneblock", "phase");
    private static final Key EVENT = Key.key("oneblock", "event");
    private static final Key DANGER = Key.key("oneblock", "danger");
    private final MessageBundle messages;
    private final HudArbitrator hud;

    OneBlockFeedback(MessageBundle messages, HudArbitrator hud) {
        this.messages = messages;
        this.hud = hud;
    }

    void after(Player player, Settings settings, @Nullable OneBlockRoutes route, OneBlockLiveProgress live,
               StageView before, StageView after) {
        OneBlockGame j = live.run.game;
        var cfg = j.rules.visual;
        if (j.notice != null && j.on(OneBlockServices.Kind.HUD)) {
            var local = j.rules.translation(player, j.notice);
            hud.setActionBar(player, EVENT, cfg.event.priority(), local == null ? messages.render(j.notice) : local, cfg.event.durationMs());
        }
        boolean changed = before.phase() != after.phase();
        if (j.on(OneBlockServices.Kind.ALERTS) && danger(live, after.phase())) {
            hud.setActionBar(player, DANGER, cfg.alert.priority(), messages.render("oneblock.danger", cfg.warning), cfg.alert.durationMs());
        }
        if (!j.on(OneBlockServices.Kind.HUD)) return;
        if (changed && showPhase(j, route)) {
            player.sendMessage(messages.render("oneblock.phase-up", after.phase().titleComponent(), after.minedCount()));
        }
        display(player, settings, route, after, changed, j);
    }

    private static boolean showPhase(OneBlockGame j, @Nullable OneBlockRoutes route) {
        return route == null || j.rank() == 0 && j.get(OW) <= j.overworld();
    }

    private void display(Player player, Settings settings, @Nullable OneBlockRoutes route, StageView after,
                         boolean changed, OneBlockGame j) {
        int interval = settings.actionBarInterval();
        if (interval == 0 || !changed && after.minedCount() % interval != 0) return;
        Component bar = route == null ? messages.render("oneblock.actionbar", after.phase().titleComponent(), after.minedCount())
                : messages.render("oneblock.cycle", after.phase().titleComponent(), j.rank(), j.get(PROGRESS), j.required(),
                        j.get(LEFT), j.get(DUE));
        hud.setActionBar(player, PROGRESS_KEY, j.rules.visual.progress.priority(), bar, j.rules.visual.progress.durationMs());
    }

    private static boolean danger(OneBlockLiveProgress live, PhaseConfig phase) {
        int distance = live.run.game.rules.visual.warning;
        int ahead = live.run.game.vanilla() ? live.stage() + distance
                : OneBlockRoutes.local(live.run.game, live.role, live.minedCount() + distance - 1);
        for (MilestoneSpec ms : phase.replaceMilestones()) if (ms.matchesStage(ahead)) return false;
        for (MilestoneSpec ms : phase.overlayMilestones()) if (ms.matchesStage(ahead)) return true;
        return false;
    }
}

package com.aether.sky.addon.quests;

import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.integration.SoftPluginBinder;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.IslandQuestBridge;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Binds the island quest scope to a provider while AetherQuests is enabled. */
public final class QuestsPlugin extends AetherPlugin implements IslandQuestBridge {
    private SkyService sky;
    private volatile @Nullable Provider provider;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        publishService(IslandQuestBridge.class, this);
        registerListener(new Triggers());
        ctx.scope().own(SoftPluginBinder.bind(this, "AetherQuests", this::attach, null));
    }

    private @Nullable Registration attach() {
        var target = AetherServiceHub.find(Provider.class);
        if (target == null) return null;
        var registration = target.register("ISLAND", this);
        provider = target;
        return () -> {
            provider = null;
            registration.close();
        };
    }

    @Override public CompletableFuture<Scope> scope(UUID player) {
        var island = sky.member(player);
        if (island == null) return CompletableFuture.failedFuture(new SkyProblem("errors.membership"));
        return sky.load(island.id()).thenApply(data -> {
            var members = sky.members(data.id());
            if (!members.contains(player)) throw new SkyProblem("errors.stale");
            return new Scope(data.id(), data.owner(), members, level(data.id()));
        });
    }

    private static long level(UUID id) {
        var growth = AetherServiceHub.find(IslandGrowthService.class);
        return growth == null ? 0 : growth.rank(id).level();
    }

    private final class Triggers implements Listener {
        @EventHandler
        public void committed(SkyChangeEvent event) {
            Provider target = provider;
            UUID island = event.island().id();
            if (target != null) target.trigger(island, event.kind(), level(island));
        }
    }
}

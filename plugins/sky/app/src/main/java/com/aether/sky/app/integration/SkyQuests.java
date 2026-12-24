package com.aether.sky.app.integration;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.integration.SoftPluginBinder;
import com.aether.gameplay.quest.IslandQuestBridge;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.AetherSkyPlugin;
import com.aether.sky.app.config.SkyConfig;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** Built-in soft bridge forwarding Sky island scopes and mutations to an external quest provider. */
public final class SkyQuests implements IslandQuestBridge {
    private final AetherSkyPlugin plugin;
    private final SkyService sky;
    private final java.util.function.Supplier<SkyConfig.Integrations> cfgSupplier;
    private final AtomicReference<@Nullable Provider> active = new AtomicReference<>();

    public SkyQuests(AetherSkyPlugin plugin, SkyService sky, java.util.function.Supplier<SkyConfig.Integrations> cfgSupplier) {
        this.plugin = plugin;
        this.sky = sky;
        this.cfgSupplier = cfgSupplier;
    }

    public void install(ResourceScope scope) {
        scope.own(SoftPluginBinder.bind(plugin, "AetherQuests", this::attach, () -> active.set(null)));
        plugin.registerListener(new QuestListener());
    }

    private ResourceScope.@Nullable Registration attach() {
        Provider found = AetherServiceHub.find(Provider.class);
        if (found == null) return null;
        active.set(found);
        ResourceScope.Registration reg = found.register("ISLAND", this);
        return () -> {
            active.compareAndSet(found, null);
            reg.close();
        };
    }

    @Override
    public CompletableFuture<@Nullable Scope> scope(UUID player) {
        Island island = sky.member(player);
        if (island == null) return CompletableFuture.completedFuture(null);
        return sky.load(island.id()).thenApply(data -> {
            var growth = AetherServiceHub.find(IslandGrowthService.class);
            long level = growth == null ? 0L : growth.rank(data.id()).level();
            return new Scope(data.id(), data.owner(), sky.members(data.id()), level);
        });
    }

    private final class QuestListener implements Listener {
        @EventHandler
        public void changed(SkyEvents.Changed event) {
            if (!cfgSupplier.get().quests()) return;
            Provider target = active.get();
            if (target == null) return;
            UUID islandId = event.island().id();
            SkyEvents.Changed.Kind kind = event.kind();
            plugin.scheduler().runAsync(() -> {
                var growth = AetherServiceHub.find(IslandGrowthService.class);
                long level = growth == null ? 0L : growth.rank(islandId).level();
                target.trigger(islandId, kind.name(), level);
            });
        }
    }
}

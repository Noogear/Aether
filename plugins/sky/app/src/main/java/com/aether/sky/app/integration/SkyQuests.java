package com.aether.sky.app.integration;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.gameplay.quest.IslandQuestBridge;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Built-in soft bridge forwarding Sky island scopes and mutations to an external quest provider. */
public final class SkyQuests implements IslandQuestBridge {
    private final AetherPlugin plugin;
    private final SkyService sky;
    private final java.util.function.Supplier<SkyConfig.Integrations> cfgSupplier;
    private final KeyedCoalescer.Ordered<UUID> events = new KeyedCoalescer.Ordered<>();

    public SkyQuests(AetherPlugin plugin, SkyService sky, java.util.function.Supplier<SkyConfig.Integrations> cfgSupplier) {
        this.plugin = plugin;
        this.sky = sky;
        this.cfgSupplier = cfgSupplier;
    }

    public void install(ResourceScope scope) {
        SoftPluginBinder.bindScoped(plugin, "AetherQuests", this::attach, scope);
    }

    private ResourceScope.@Nullable Registration attach() {
        Provider found = AetherServiceHub.find(Provider.class);
        if (found == null) return null;
        var listener = new QuestListener(found);
        var registration = found.register("ISLAND", this);
        ResourceScope.Registration subscription;
        try {
            subscription = plugin.registerListener(listener);
        } catch (RuntimeException | Error failure) {
            registration.close();
            throw failure;
        }
        return () -> {
            listener.closed = true;
            subscription.close();
            registration.close();
        };
    }

    @Override
    public CompletableFuture<@Nullable Scope> scope(UUID player) {
        Island island = sky.member(player);
        if (island == null) return CompletableFuture.completedFuture(null);
        return sky.load(island.id())
                .thenCompose(data -> sky.membersAsync(data.id()).thenApply(members -> {
                    var growth = AetherServiceHub.find(IslandGrowthService.class);
                    long level = growth == null ? 0L : growth.rank(data.id()).level();
                    return new Scope(data.id(), data.owner(), members, level);
                }))
                .exceptionally(ex -> {
                    Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
                    if (cause instanceof SkyProblem problem && "errors.unavailable".equals(problem.key())) return null;
                    throw ex instanceof RuntimeException r ? r : new CompletionException(ex);
                });
    }

    private final class QuestListener implements Listener {
        private final Provider target;
        private volatile boolean closed;

        QuestListener(Provider target) { this.target = target; }

        @EventHandler
        public void changed(SkyEvents.Changed event) {
            if (closed || !cfgSupplier.get().quests()) return;
            UUID islandId = event.island().id();
            SkyEvents.Changed.Kind kind = event.kind();
            events.submit(islandId, () -> CompletableFuture.runAsync(() -> {
                if (closed || !cfgSupplier.get().quests()) return;
                var growth = AetherServiceHub.find(IslandGrowthService.class);
                long level = growth == null ? 0L : growth.rank(islandId).level();
                target.trigger(islandId, kind.name(), level);
            }, plugin.scheduler()::runAsync)).whenComplete((v, error) -> {
                if (error != null) plugin.getSLF4JLogger().error("Quest event {} failed for {}", kind, islandId, error);
            });
        }
    }
}

package com.aether.host;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolIngress;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.scene.ParticleFx;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.spatial.PlayerSpatialListener;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.view.MenuExtensionRegistry;
import com.aether.engine.ui.view.MenuRefreshBus;
import com.aether.engine.world.WorldEditEngine;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.hook.ExternalHooks;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.Bukkit;

import java.util.List;
import java.util.UUID;

/**
 * Single deployable AetherLib host plugin installing {@link AetherServiceHub} and exporting
 * all shared engines to child business plugins via Paper's {@code join-classpath: true}.
 */
public final class AetherLibPlugin extends AetherPlugin {

    @Override
    protected void onBeforeContainerStart(ComponentContainer root) {
        AetherServiceHub.install(this, root);
    }

    @Override
    protected List<Object> components() {
        return List.of(new CoreEnginesComponent());
    }

    private final class CoreEnginesComponent implements ComponentLifecycle {

        @Override
        public int priority() {
            return -1000;
        }

        @Override
        public void onStart(ComponentContext ctx) {
            BackgroundIoExecutor io = ctx.scope().own(new BackgroundIoExecutor("aether-io", 32));
            ctx.register(BackgroundIoExecutor.class, io);

            ShardedEventLoopGroup loops = ctx.scope().own(new ShardedEventLoopGroup(
                    "aether-engine", 0, null, ex -> getSLF4JLogger().error("Engine shard error", ex)
            ));
            loops.startAll();
            ctx.register(ShardedEventLoopGroup.class, loops);

            ProtocolIngress ingress = ctx.scope().own(new ProtocolIngress(loops));
            ingress.installChannelListener();
            registerListener(ingress);
            ingress.attachPlayers(Bukkit.getOnlinePlayers());
            ctx.register(ProtocolIngress.class, ingress);

            PacketTransport transport = new PacketTransport(loops, ingress);
            ctx.register(PacketTransport.class, transport);

            PlayerSpatialService spatial = ctx.scope().own(new PlayerSpatialService(ingress));
            spatial.attachPlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerSpatialService.class, spatial);

            SceneEngine scenes = ctx.scope().own(new SceneEngine(transport, ingress, spatial));
            ctx.register(SceneEngine.class, scenes);
            ctx.register(ParticleFx.class, new ParticleFx(transport));
            ctx.register(WorldEditEngine.class, new WorldEditEngine(scheduler(), transport));
            registerHudAndGameplayServices(ctx, spatial);
            registerAdminCommands(loops);
            getSLF4JLogger().info("AetherLib V3 host online (engine shards={}, hooks={})", loops.workerCount(), formatHookSummary());
        }

        private void registerHudAndGameplayServices(ComponentContext ctx, PlayerSpatialService spatial) {
            ctx.register(AetherScheduler.class, scheduler());
            HudArbitrator hud = ctx.scope().own(new HudArbitrator());
            hud.start(scheduler());
            ctx.scope().own(spatial.addListener(new PlayerSpatialListener() {
                @Override
                public void onDisconnected(UUID playerId) {
                    hud.onPlayerQuit(playerId);
                }
            }));
            ctx.register(HudArbitrator.class, hud);
            ctx.register(MenuRefreshBus.class, ctx.scope().own(new MenuRefreshBus()));
            ctx.register(MenuExtensionRegistry.class, new MenuExtensionRegistry());
            ctx.register(CooldownStore.class, new CooldownStore());
        }
    }

    private void registerAdminCommands(ShardedEventLoopGroup loops) {
        AetherBrigadier.register(this, commands -> commands.register(
                Commands.literal("aether")
                        .requires(AetherBrigadier.requirePermission("aether.admin"))
                        .then(Commands.literal("info").executes(ctx -> {
                            ctx.getSource().sendRichReply(
                                    "<gold>[AetherLib V3]</gold> <gray>Shards:</gray> <white>" + loops.workerCount()
                                            + "</white> <gray>| Hooks:</gray> <white>" + formatHookSummary() + "</white>"
                            );
                            return 1;
                        }))
                        .then(Commands.literal("reload").executes(ctx -> {
                            var source = ctx.getSource();
                            reloadComponentsAsync().whenComplete((report, error) -> {
                                if (error != null) {
                                    source.sendRichFailure("<red>Reload error: " + error.getMessage() + "</red>");
                                    return;
                                }
                                switch (report) {
                                    case ReloadReport.Success ok -> source.sendRichSuccess(
                                            "<green>AetherLib reloaded " + ok.reloadedCount() + " component(s) in "
                                                    + (ok.elapsedNanos() / 1_000_000L) + "ms.</green>"
                                    );
                                    case ReloadReport.Failure fail -> source.sendRichFailure(
                                            "<red>Reload failed at " + fail.phase() + ": " + String.join("; ", fail.errors()) + "</red>"
                                    );
                                }
                            });
                            return 1;
                        }))
                        .build(),
                "AetherLib V3 diagnostics and reload"
        ));
    }

    private static String formatHookSummary() {
        StringBuilder sb = new StringBuilder();
        for (ExternalHooks hook : ExternalHooks.values()) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(hook.pluginName()).append('=').append(hook.isEnabled() ? "ON" : "off");
        }
        return sb.toString();
    }
}

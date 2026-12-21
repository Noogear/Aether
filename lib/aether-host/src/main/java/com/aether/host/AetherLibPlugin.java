package com.aether.host;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CraftEngineHook;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolIngress;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.ExternalHooks;
import com.aether.engine.scene.ParticleFx;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.skin.SkinService;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.view.MenuExtensionRegistry;
import com.aether.engine.ui.view.MenuNavHub;
import com.aether.engine.ui.view.MenuRefreshBus;
import com.aether.engine.world.WorldEditEngine;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.hook.BlueMapHook;
import com.aether.gameplay.hook.PermissionService;
import com.aether.gameplay.hook.PlaceholderApiHook;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ManagedBlockService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;

import java.util.List;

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
            BackgroundIoExecutor io = ctx.scope().own(new BackgroundIoExecutor(
                    "aether-io", BackgroundIoExecutor.IoDomain.GENERAL.defaultConcurrency()
            ));
            ctx.register(BackgroundIoExecutor.class, io);

            ShardedEventLoopGroup loops = ctx.scope().own(new ShardedEventLoopGroup(
                    "aether-engine", 0, null, ex -> getSLF4JLogger().error("Engine shard error", ex)
            ));
            loops.startAll();
            ctx.register(ShardedEventLoopGroup.class, loops);

            registerProtocolAndSceneEngines(ctx, loops);
            registerHudAndGameplayServices(ctx, io);
            registerExternalHooks(ctx, io);
            registerAdminCommands(loops);
            getSLF4JLogger().info("AetherLib V3 host online (engine shards={}, hooks={})", loops.workerCount(), formatHookSummary());
        }

        private void registerProtocolAndSceneEngines(ComponentContext ctx, ShardedEventLoopGroup loops) {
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
            registerListener(scenes);
            ctx.register(SceneEngine.class, scenes);
            ctx.register(ParticleFx.class, new ParticleFx(transport));

            WorldEditEngine worldEdit = ctx.scope().own(new WorldEditEngine(scheduler(), transport));
            registerListener(worldEdit);
            ctx.register(WorldEditEngine.class, worldEdit);
        }

        private void registerHudAndGameplayServices(ComponentContext ctx, BackgroundIoExecutor io) {
            HudArbitrator hud = ctx.scope().own(new HudArbitrator());
            registerListener(hud);
            hud.start(scheduler());
            ctx.register(HudArbitrator.class, hud);

            ItemRegistry items = ctx.scope().own(new ItemRegistry());
            BlockRegistry blocks = ctx.scope().own(new BlockRegistry());
            ctx.scope().own(items.attachOwnerCleanup(AetherLibPlugin.this, blocks));
            ctx.register(ItemRegistry.class, items);
            ctx.register(BlockRegistry.class, blocks);

            ctx.register(MenuRefreshBus.class, ctx.scope().own(new MenuRefreshBus()));
            ctx.register(MenuExtensionRegistry.class, new MenuExtensionRegistry());
            MenuNavHub navHub = ctx.scope().own(new MenuNavHub());
            registerListener(navHub);
            ctx.register(MenuNavHub.class, navHub);
            ctx.register(CooldownStore.class, new CooldownStore(CooldownStore.DEFAULT_MAX_OWNERS));

            PlayerVisibilityService visibility = ctx.scope().own(new PlayerVisibilityService());
            registerListener(visibility);
            visibility.attachOnlinePlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerVisibilityService.class, visibility);

            ProtectionService protection = ctx.scope().own(ProtectionService.createDefault());
            ctx.register(ProtectionService.class, protection);
            ctx.register(CombatProtectionService.class, ctx.scope().own(new CombatProtectionService(protection)));
            ctx.register(RegionQuotaService.class, ctx.scope().own(new RegionQuotaService()));
            ManagedBlockService managedBlocks = ctx.scope().own(new ManagedBlockService(
                    AetherLibPlugin.this, scheduler(), io, getDataPath().resolve("temp-blocks.bin")
            ));
            managedBlocks.recoverFromDisk();
            ctx.register(ManagedBlockService.class, managedBlocks);
        }

        private void registerExternalHooks(ComponentContext ctx, BackgroundIoExecutor io) {
            CraftEngineHook.install(
                    AetherLibPlugin.this, ctx.get(ItemRegistry.class), ctx.get(BlockRegistry.class), ctx.scope()
            );
            ctx.register(SkinService.class, ctx.scope().own(new SkinService(AetherLibPlugin.this, io)));
            PlaceholderService placeholders = ctx.scope().own(new PlaceholderService());
            ctx.register(PlaceholderService.class, placeholders);
            PlaceholderApiHook.install(AetherLibPlugin.this, placeholders, ctx.scope());
            ctx.register(PermissionService.class, ctx.scope().own(new PermissionService(AetherLibPlugin.this, scheduler())));
            ctx.register(BlueMapHook.class, ctx.scope().own(new BlueMapHook(AetherLibPlugin.this)));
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
                        .then(Commands.literal("reload").executes(ctx -> executeReloadCommand(ctx.getSource())))
                        .build(),
                "AetherLib V3 diagnostics and reload"
        ));
    }

    private int executeReloadCommand(CommandSourceStack source) {
        reloadComponentsAsync().whenComplete((report, error) -> {
            if (error != null) {
                source.sendRichFailure("<red>Reload error: " + MiniMessage.miniMessage().escapeTags(String.valueOf(error.getMessage())) + "</red>");
                return;
            }
            switch (report) {
                case ReloadReport.Success ok -> source.sendRichSuccess(
                        "<green>AetherLib reloaded " + ok.reloadedCount() + " component(s) in " + (ok.elapsedNanos() / 1_000_000L) + "ms.</green>"
                );
                case ReloadReport.Failure fail -> {
                    String safePhase = MiniMessage.miniMessage().escapeTags(fail.phase());
                    String safeMsg = MiniMessage.miniMessage().escapeTags(String.join("; ", fail.errors()));
                    source.sendRichFailure("<red>Reload failed at " + safePhase + ": " + safeMsg + "</red>");
                }
            }
        });
        return 1;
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

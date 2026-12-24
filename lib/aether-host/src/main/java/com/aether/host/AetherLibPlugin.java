package com.aether.host;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolIngress;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.skin.SkinService;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.menu.MenuExtensionRegistry;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.world.WorldEditEngine;
import com.aether.engine.world.BorderService;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.common.SignBinding;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.integration.CraftEngineHook;
import com.aether.gameplay.integration.PlaceholderApiHook;
import com.aether.gameplay.integration.SkinsRestorerHook;
import com.aether.gameplay.integration.SoftPluginBinder;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.map.BlueMapHook;
import com.aether.gameplay.permission.PermissionService;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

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

    private final class CoreEnginesComponent implements ComponentLifecycle, Reloadable {

        private @Nullable ProtectionService protectionService;
        private @Nullable PermissionService permissionService;

        @Override
        public String reloadName() {
            return "aether-host";
        }

        @Override
        public Prepared prepareReload() {
            String hookSummary = formatHookSummary();
            return () -> {
                if (protectionService != null) protectionService.invalidateAll();
                if (permissionService != null) permissionService.invalidateAll();
                getSLF4JLogger().info("AetherLib V3 host caches refreshed (hooks={})", hookSummary);
            };
        }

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
            ctx.register(SharedDatabaseRegistry.class, new SharedDatabaseRegistry());

            ShardedEventLoopGroup loops = ctx.scope().own(new ShardedEventLoopGroup(
                    "aether-engine", 0, null, ex -> getSLF4JLogger().error("Engine shard error", ex)
            ));
            loops.startAll();
            ctx.register(ShardedEventLoopGroup.class, loops);

            registerProtocolAndSceneEngines(ctx, loops);
            registerUiAndItemServices(ctx);
            registerGameplayServices(ctx, io);
            registerExternalHooks(ctx, io);
            registerAdminCommands(loops);
            getSLF4JLogger().info(
                    "AetherLib {} online (engine shards={}, hooks={})",
                    getPluginMeta().getVersion(),
                    loops.workerCount(),
                    formatHookSummary()
            );
        }

        private void registerProtocolAndSceneEngines(ComponentContext ctx, ShardedEventLoopGroup loops) {
            ProtocolIngress ingress = ctx.scope().own(new ProtocolIngress(loops));
            ingress.installChannelListener();
            ctx.scope().own(ingress.registerEvents(AetherLibPlugin.this));
            ingress.attachPlayers(Bukkit.getOnlinePlayers());
            ctx.register(ProtocolIngress.class, ingress);

            PacketTransport transport = new PacketTransport(loops, ingress);
            ctx.register(PacketTransport.class, transport);

            PlayerSpatialService spatial = ctx.scope().own(new PlayerSpatialService(ingress));
            spatial.attachPlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerSpatialService.class, spatial);

            SceneEngine scenes = ctx.scope().own(new SceneEngine(transport, ingress, spatial));
            ctx.scope().own(scenes.registerEvents(AetherLibPlugin.this));
            ctx.register(SceneEngine.class, scenes);
            ctx.register(SceneOverlayKit.class, new SceneOverlayKit(scenes, loops, spatial));
            ctx.register(ParticleFx.class, new ParticleFx(transport, spatial));

            WorldEditEngine worldEdit = ctx.scope().own(new WorldEditEngine(scheduler(), transport));
            ctx.scope().own(worldEdit.registerEvents(AetherLibPlugin.this));
            ctx.register(WorldEditEngine.class, worldEdit);
            BorderService borders = new BorderService(transport);
            ctx.scope().own(borders.registerEvents(AetherLibPlugin.this));
            ctx.register(BorderService.class, borders);
            ctx.register(ChunkTemplateImporters.class, new ChunkTemplateImporters(ctx.get(BackgroundIoExecutor.class)));
        }

        private void registerUiAndItemServices(ComponentContext ctx) {
            HudArbitrator hud = ctx.scope().own(new HudArbitrator());
            ctx.scope().own(hud.registerEvents(AetherLibPlugin.this));
            hud.start(scheduler());
            ctx.register(HudArbitrator.class, hud);

            ItemRegistry items = ctx.scope().own(new ItemRegistry());
            BlockRegistry blocks = ctx.scope().own(new BlockRegistry());
            ctx.scope().own(items.attachOwnerCleanup(AetherLibPlugin.this));
            ctx.scope().own(blocks.attachOwnerCleanup(AetherLibPlugin.this));
            ctx.register(ItemRegistry.class, items);
            ctx.register(BlockRegistry.class, blocks);

            ctx.register(MenuRefreshBus.class, ctx.scope().own(new MenuRefreshBus()));
            ctx.register(MenuExtensionRegistry.class, new MenuExtensionRegistry());
            ViewNavHub navHub = ctx.scope().own(new ViewNavHub());
            ctx.scope().own(navHub.registerEvents(AetherLibPlugin.this));
            ctx.register(ViewNavHub.class, navHub);
        }

        private void registerGameplayServices(ComponentContext ctx, BackgroundIoExecutor io) {
            CooldownStore cooldowns = new CooldownStore(CooldownStore.DEFAULT_MAX_OWNERS);
            ctx.scope().onClose(cooldowns::clearAll);
            ctx.register(CooldownStore.class, cooldowns);

            PlayerVisibilityService visibility = ctx.scope().own(new PlayerVisibilityService(scheduler()));
            ctx.scope().own(visibility.registerEvents(AetherLibPlugin.this));
            visibility.attachOnlinePlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerVisibilityService.class, visibility);

            ProtectionService protection = ctx.scope().own(ProtectionService.createDefault());
            this.protectionService = protection;
            ctx.register(ProtectionService.class, protection);
            ctx.register(CombatProtectionService.class, ctx.scope().own(new CombatProtectionService(protection)));
            ctx.register(RegionQuotaService.class, ctx.scope().own(new RegionQuotaService()));
            ManagedBlockService managedBlocks = ctx.scope().own(new ManagedBlockService(
                    AetherLibPlugin.this, scheduler(), io, getDataPath().resolve("temp-blocks.bin")
            ));
            managedBlocks.recoverFromDisk();
            ctx.register(ManagedBlockService.class, managedBlocks);
            SafeTeleportService teleports = new SafeTeleportService(scheduler(), managedBlocks, ctx.get(HudArbitrator.class));
            ctx.scope().own(teleports.registerEvents(AetherLibPlugin.this, ctx.get(PlayerSpatialService.class)));
            ctx.register(SafeTeleportService.class, teleports);
            ctx.register(PasswordHash.class, new PasswordHash(io));
            ctx.register(SignBinding.class, new SignBinding(scheduler()));
        }

        private void registerExternalHooks(ComponentContext ctx, BackgroundIoExecutor io) {
            CraftEngineHook.install(
                    AetherLibPlugin.this, ctx.get(ItemRegistry.class), ctx.get(BlockRegistry.class), ctx.scope()
            );
            SkinService skins = ctx.scope().own(new SkinService(AetherLibPlugin.this, io));
            ctx.register(SkinService.class, skins);
            SkinsRestorerHook.install(AetherLibPlugin.this, skins, ctx.scope());
            PlaceholderService placeholders = ctx.scope().own(new PlaceholderService());
            ctx.register(PlaceholderService.class, placeholders);
            PlaceholderApiHook.install(AetherLibPlugin.this, placeholders, ctx.scope());
            PermissionService permissions = ctx.scope().own(new PermissionService(AetherLibPlugin.this, scheduler()));
            this.permissionService = permissions;
            ctx.register(PermissionService.class, permissions);
            ctx.register(BlueMapHook.class, ctx.scope().own(new BlueMapHook(AetherLibPlugin.this)));
        }
    }

    private void registerAdminCommands(ShardedEventLoopGroup loops) {
        AetherBrigadier.register(this, commands -> commands.register(
                Commands.literal("aether")
                        .requires(AetherBrigadier.requirePermission("aether.admin"))
                        .then(Commands.literal("info").executes(ctx -> {
                            String ver = MiniMessage.miniMessage().escapeTags(getPluginMeta().getVersion());
                            ctx.getSource().sendRichReply(
                                    "<gold>[AetherLib " + ver + "]</gold> <gray>Shards:</gray> <white>" + loops.workerCount()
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
        return SoftPluginBinder.formatStatusSummary();
    }
}

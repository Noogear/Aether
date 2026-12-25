package com.aether.host;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.bootstrap.CompatBootstrap;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.registry.RegistryHub;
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
import com.aether.engine.world.BorderService;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.engine.world.WorldEditEngine;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.common.SignBinding;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.map.WebMapService;
import com.aether.gameplay.permission.PermissionService;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.gameplay.teleport.SafeTeleportService;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Single deployable AetherLib host plugin installing {@link AetherServiceHub} and exporting
 * shared registries and platform engines to child business plugins via Paper's {@code join-classpath: true}.
 */
public final class AetherHostPlugin extends AetherPlugin {

    private final RegistryHub registryHub;

    public AetherHostPlugin() {
        this(AetherBootstrap.createDefaultHub());
    }

    public AetherHostPlugin(RegistryHub registryHub) {
        this.registryHub = Objects.requireNonNull(registryHub, "registryHub");
    }

    @Override
    protected void onBeforeContainerStart(ComponentContainer root) {
        root.scope().own(registryHub);
        root.register(RegistryHub.class, registryHub);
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
        public StageId stage() {
            return StageId.INTEGRATIONS;
        }

        @Override
        public Prepared prepareReload() {
            String hookSummary = CompatBootstrap.formatStatusSummary();
            return () -> {
                if (protectionService != null) protectionService.invalidateAll();
                if (permissionService != null) permissionService.invalidateAll();
                getSLF4JLogger().info("AetherLib V4 host caches refreshed (hooks={})", hookSummary);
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
            AetherHostCommands.register(AetherHostPlugin.this, loops, CompatBootstrap::formatStatusSummary);
            getSLF4JLogger().info(
                    "AetherLib {} online (engine shards={}, registries={}, hooks={})",
                    getPluginMeta().getVersion(),
                    loops.workerCount(),
                    registryHub.size(),
                    CompatBootstrap.formatStatusSummary()
            );
        }

        private void registerProtocolAndSceneEngines(ComponentContext ctx, ShardedEventLoopGroup loops) {
            ProtocolIngress ingress = ctx.scope().own(new ProtocolIngress(loops));
            ingress.installChannelListener();
            ctx.scope().own(ingress.registerEvents(AetherHostPlugin.this));
            ingress.attachPlayers(Bukkit.getOnlinePlayers());
            ctx.register(ProtocolIngress.class, ingress);

            PacketTransport transport = new PacketTransport(loops, ingress);
            ctx.register(PacketTransport.class, transport);

            PlayerSpatialService spatial = ctx.scope().own(new PlayerSpatialService(ingress));
            spatial.attachPlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerSpatialService.class, spatial);

            SceneEngine scenes = ctx.scope().own(new SceneEngine(transport, ingress, spatial));
            ctx.scope().own(scenes.registerEvents(AetherHostPlugin.this));
            ctx.register(SceneEngine.class, scenes);
            ctx.register(SceneOverlayKit.class, new SceneOverlayKit(scenes, loops, spatial));
            ctx.register(ParticleFx.class, new ParticleFx(transport, spatial));

            WorldEditEngine worldEdit = ctx.scope().own(new WorldEditEngine(scheduler(), transport));
            ctx.scope().own(worldEdit.registerEvents(AetherHostPlugin.this));
            ctx.register(WorldEditEngine.class, worldEdit);
            BorderService borders = new BorderService(transport);
            ctx.scope().own(borders.registerEvents(AetherHostPlugin.this));
            ctx.register(BorderService.class, borders);
            ctx.register(ChunkTemplateImporters.class, new ChunkTemplateImporters(ctx.get(BackgroundIoExecutor.class)));
        }

        private void registerUiAndItemServices(ComponentContext ctx) {
            HudArbitrator hud = ctx.scope().own(new HudArbitrator());
            ctx.scope().own(hud.registerEvents(AetherHostPlugin.this));
            hud.start(scheduler());
            ctx.register(HudArbitrator.class, hud);

            ItemRegistry items = ctx.scope().own(new ItemRegistry(registryHub));
            BlockRegistry blocks = ctx.scope().own(new BlockRegistry(registryHub));
            ctx.scope().own(items.attachOwnerCleanup(AetherHostPlugin.this));
            ctx.scope().own(blocks.attachOwnerCleanup(AetherHostPlugin.this));
            ctx.register(ItemRegistry.class, items);
            ctx.register(BlockRegistry.class, blocks);

            ctx.register(MenuRefreshBus.class, ctx.scope().own(new MenuRefreshBus()));
            ctx.register(MenuExtensionRegistry.class, new MenuExtensionRegistry());
            ViewNavHub navHub = ctx.scope().own(new ViewNavHub());
            ctx.scope().own(navHub.registerEvents(AetherHostPlugin.this));
            ctx.register(ViewNavHub.class, navHub);
        }

        private void registerGameplayServices(ComponentContext ctx, BackgroundIoExecutor io) {
            CooldownStore cooldowns = new CooldownStore(CooldownStore.DEFAULT_MAX_OWNERS);
            ctx.scope().onClose(cooldowns::clearAll);
            ctx.register(CooldownStore.class, cooldowns);

            PlayerVisibilityService visibility = ctx.scope().own(new PlayerVisibilityService(scheduler()));
            ctx.scope().own(visibility.registerEvents(AetherHostPlugin.this));
            visibility.attachOnlinePlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerVisibilityService.class, visibility);

            ProtectionService protection = ctx.scope().own(ProtectionService.createDefault(registryHub));
            this.protectionService = protection;
            ctx.register(ProtectionService.class, protection);
            ctx.register(CombatProtectionService.class, ctx.scope().own(new CombatProtectionService(protection, registryHub)));
            ctx.register(RegionQuotaService.class, ctx.scope().own(new RegionQuotaService(registryHub)));
            ManagedBlockService managedBlocks = ctx.scope().own(new ManagedBlockService(
                    AetherHostPlugin.this, scheduler(), io, getDataPath().resolve("temp-blocks.bin")
            ));
            managedBlocks.recoverFromDisk();
            ctx.register(ManagedBlockService.class, managedBlocks);
            SafeTeleportService teleports = new SafeTeleportService(scheduler(), managedBlocks, ctx.get(HudArbitrator.class));
            ctx.scope().own(teleports.registerEvents(AetherHostPlugin.this, ctx.get(PlayerSpatialService.class)));
            ctx.register(SafeTeleportService.class, teleports);
            ctx.register(PasswordHash.class, new PasswordHash(io));
            ctx.register(SignBinding.class, new SignBinding(scheduler()));
        }

        private void registerExternalHooks(ComponentContext ctx, BackgroundIoExecutor io) {
            SkinService skins = ctx.scope().own(new SkinService(AetherHostPlugin.this, io));
            ctx.register(SkinService.class, skins);
            PlaceholderService placeholders = ctx.scope().own(new PlaceholderService());
            ctx.register(PlaceholderService.class, placeholders);
            PermissionService permissions = ctx.scope().own(new PermissionService(scheduler()));
            this.permissionService = permissions;
            ctx.register(PermissionService.class, permissions);
            ctx.register(WebMapService.class, ctx.scope().own(new WebMapService()));
            CompatBootstrap.installAll(new CompatContext(AetherHostPlugin.this, container(), ctx.scope()));
        }
    }
}

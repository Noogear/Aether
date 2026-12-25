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
import com.aether.engine.assembly.EngineAssembly;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.session.SessionRegistry;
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
 * shared registries, unified player sessions, and platform engines to child business plugins.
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

        @Override public String reloadName() { return "aether-host"; }
        @Override public StageId stage() { return StageId.INTEGRATIONS; }
        @Override public int priority() { return -1000; }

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

            EngineAssembly.Bundle engine = EngineAssembly.install(
                    AetherHostPlugin.this, ctx, registryHub, loops, scheduler(), io
            );
            registerGameplayServices(ctx, io, engine);
            registerExternalHooks(ctx);
            AetherHostCommands.register(AetherHostPlugin.this, loops, CompatBootstrap::formatStatusSummary);
            getSLF4JLogger().info(
                    "AetherLib {} online (engine shards={}, registries={}, hooks={})",
                    getPluginMeta().getVersion(),
                    loops.workerCount(),
                    registryHub.size(),
                    CompatBootstrap.formatStatusSummary()
            );
        }

        private void registerGameplayServices(
                ComponentContext ctx, BackgroundIoExecutor io, EngineAssembly.Bundle engine
        ) {
            SessionRegistry sessions = engine.sessions();
            CooldownStore cooldowns = new CooldownStore(CooldownStore.DEFAULT_MAX_OWNERS);
            ctx.scope().onClose(cooldowns::clearAll);
            ctx.register(CooldownStore.class, cooldowns);

            PlayerVisibilityService visibility = ctx.scope().own(new PlayerVisibilityService(scheduler(), sessions));
            ctx.scope().own(visibility.registerEvents(AetherHostPlugin.this));
            visibility.attachOnlinePlayers(Bukkit.getOnlinePlayers());
            ctx.register(PlayerVisibilityService.class, visibility);

            ProtectionService protection = ctx.scope().own(ProtectionService.createDefault(registryHub));
            this.protectionService = protection;
            ctx.register(ProtectionService.class, protection);
            ctx.register(CombatProtectionService.class, ctx.scope().own(new CombatProtectionService(protection, registryHub)));
            ctx.register(RegionQuotaService.class, ctx.scope().own(new RegionQuotaService(registryHub)));
            ManagedBlockService managedBlocks = ctx.scope().own(new ManagedBlockService(
                    AetherHostPlugin.this, scheduler(), engine.worlds(), io, getDataPath().resolve("temp-blocks.wal")
            ));
            managedBlocks.recoverFromDisk();
            ctx.register(ManagedBlockService.class, managedBlocks);
            SafeTeleportService teleports = new SafeTeleportService(scheduler(), managedBlocks, engine.hud(), sessions);
            ctx.scope().own(teleports.registerEvents(AetherHostPlugin.this, engine.spatial()));
            ctx.register(SafeTeleportService.class, teleports);
            ctx.register(PasswordHash.class, new PasswordHash(io));
            ctx.register(SignBinding.class, new SignBinding(scheduler()));
        }

        private void registerExternalHooks(ComponentContext ctx) {
            PermissionService permissions = ctx.scope().own(new PermissionService(scheduler()));
            this.permissionService = permissions;
            ctx.register(PermissionService.class, permissions);
            ctx.register(WebMapService.class, ctx.scope().own(new WebMapService()));
            CompatBootstrap.installAll(new CompatContext(AetherHostPlugin.this, container(), ctx.scope()));
        }
    }
}

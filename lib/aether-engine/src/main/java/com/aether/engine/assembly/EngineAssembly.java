package com.aether.engine.assembly;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.registry.RegistryHub;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpriteResolver;
import com.aether.engine.text.ItemSpriteLookup;
import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.skin.SkinService;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.menu.MenuExtensionRegistry;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.view.canvas.CanvasPackAssets;
import com.aether.engine.ui.view.canvas.CanvasService;
import com.aether.engine.ui.view.canvas.SpaceFont;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewServices;
import com.aether.engine.virtualblock.VirtualBlockService;
import com.aether.engine.world.BorderService;
import com.aether.engine.world.ChunkOccupancyScanner;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.engine.world.WorldEditEngine;
import com.aether.engine.world.chunk.AetherWorldManager;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/**
 * Deterministic DAG assembler constructing and registering all core {@code lib:aether-engine}
 * services around a single shared {@link SessionRegistry} and {@link ProtocolPipeline}.
 */
public final class EngineAssembly {

    /** Assembled engine services exposed to host bootstrapping. */
    public record Bundle(
            SessionRegistry sessions,
            AetherWorldManager worlds,
            HudArbitrator hud
    ) {}

    private EngineAssembly() {}

    /** Instantiates, wires, and registers all engine services into {@code ctx}. */
    public static Bundle install(
            Plugin hostPlugin,
            ComponentContext ctx,
            RegistryHub registryHub,
            ShardedEventLoopGroup loops,
            AetherScheduler scheduler,
            BackgroundIoExecutor io
    ) {
        SessionRegistry sessions = installSessions(hostPlugin, ctx);
        ProtocolPipeline pipeline = installPipeline(ctx, loops, sessions);
        ctx.register(VirtualBlockService.class, ctx.scope().own(new VirtualBlockService(hostPlugin, pipeline, sessions)));
        PacketTransport transport = new PacketTransport(loops, pipeline);
        ctx.register(PacketTransport.class, transport);
        PlayerSpatialService spatial = ctx.scope().own(new PlayerSpatialService(pipeline));
        spatial.registerEvents(hostPlugin);
        ctx.register(PlayerSpatialService.class, spatial);
        SceneEngine scenes = installSceneAndWorld(hostPlugin, ctx, loops, scheduler, io, pipeline, transport, spatial);
        AetherWorldManager worlds = ctx.get(AetherWorldManager.class);
        HudArbitrator hud = installUiAndItems(hostPlugin, ctx, registryHub, loops, sessions, io);
        installTextAndSkins(ctx, sessions, io);
        return new Bundle(sessions, worlds, hud);
    }

    private static SessionRegistry installSessions(Plugin hostPlugin, ComponentContext ctx) {
        SessionRegistry sessions = ctx.scope().own(new SessionRegistry());
        ctx.scope().own(sessions.registerEvents(hostPlugin));
        ctx.register(SessionRegistry.class, sessions);
        return sessions;
    }

    private static ProtocolPipeline installPipeline(
            ComponentContext ctx, ShardedEventLoopGroup loops, SessionRegistry sessions
    ) {
        ProtocolPipeline pipeline = ctx.scope().own(new ProtocolPipeline(loops, sessions));
        pipeline.installChannelListener();
        ctx.register(ProtocolPipeline.class, pipeline);
        ctx.register(com.aether.engine.protocol.ItemPacketOverlayService.class, pipeline.itemOverlays());
        return pipeline;
    }

    private static SceneEngine installSceneAndWorld(
            Plugin hostPlugin, ComponentContext ctx, ShardedEventLoopGroup loops,
            AetherScheduler scheduler, BackgroundIoExecutor io,
            ProtocolPipeline pipeline, PacketTransport transport, PlayerSpatialService spatial
    ) {
        ParticleBudget particleBudget = ctx.scope().own(new ParticleBudget(pipeline.sessions()));
        ctx.register(ParticleBudget.class, particleBudget);
        particleBudget.start(scheduler);
        SceneEngine scenes = ctx.scope().own(new SceneEngine(transport, pipeline, spatial, particleBudget));
        ctx.scope().own(scenes.registerEvents(hostPlugin));
        ctx.register(SceneEngine.class, scenes);
        AetherWorldManager worlds = ctx.scope().own(new AetherWorldManager());
        ctx.scope().own(worlds.registerEvents(hostPlugin));
        worlds.attachLoadedWorlds(Bukkit.getWorlds());
        ctx.register(AetherWorldManager.class, worlds);
        ctx.register(SceneOverlayKit.class, new SceneOverlayKit(scenes, loops, spatial));
        ctx.register(ParticleFx.class, new ParticleFx(transport, spatial, particleBudget));
        WorldEditEngine worldEdit = ctx.scope().own(new WorldEditEngine(scheduler, transport));
        ctx.scope().own(worldEdit.registerEvents(hostPlugin));
        ctx.register(WorldEditEngine.class, worldEdit);
        ctx.register(ChunkOccupancyScanner.class, new ChunkOccupancyScanner(scheduler, io));
        BorderService borders = new BorderService(transport);
        ctx.scope().own(borders.registerEvents(hostPlugin));
        ctx.register(BorderService.class, borders);
        ctx.register(ChunkTemplateImporters.class, new ChunkTemplateImporters(io));
        return scenes;
    }

    private static HudArbitrator installUiAndItems(
            Plugin hostPlugin, ComponentContext ctx, RegistryHub registryHub,
            ShardedEventLoopGroup loops, SessionRegistry sessions, BackgroundIoExecutor io
    ) {
        HudArbitrator hud = ctx.scope().own(new HudArbitrator(sessions, loops));
        ctx.register(HudArbitrator.class, hud);
        Key viewMessage = Key.key("aether", "view_message");
        ctx.register(ViewServices.ActionBarOutput.class,
                (player, text) -> hud.setActionBar(player, viewMessage, 50, text, 3000L));
        ItemRegistry items = ctx.scope().own(new ItemRegistry(registryHub));
        BlockRegistry blocks = ctx.scope().own(new BlockRegistry(registryHub));
        ctx.scope().own(items.attachOwnerCleanup(hostPlugin));
        ctx.scope().own(blocks.attachOwnerCleanup(hostPlugin));
        ctx.register(ItemRegistry.class, items);
        ctx.register(BlockRegistry.class, blocks);
        ItemSpriteResolver spriteResolver = new ItemSpriteResolver(items);
        spriteResolver.reloadOverrides(hostPlugin.getDataPath().resolve("vanilla-sprites-override.tsv"));
        ctx.register(ItemSpriteResolver.class, spriteResolver);
        ctx.register(ItemSpriteLookup.class, spriteResolver);
        CanvasService canvas = ctx.scope().own(new CanvasService(
                SpaceFont.DEFAULT_NAMESPACE,
                CanvasPackAssets.DEFAULT_MAX_OFFSETS,
                hostPlugin.getDataPath().resolve("canvas-pack"),
                hostPlugin.getDataPath().resolve("glyph-widths.yml"),
                io.lane(BackgroundIoExecutor.IoDomain.DISK)
        ));
        canvas.schedulePackSync();
        ctx.register(CanvasService.class, canvas);
        ctx.register(MenuRefreshBus.class, ctx.scope().own(new MenuRefreshBus()));
        ctx.register(MenuExtensionRegistry.class, new MenuExtensionRegistry());
        ctx.register(ViewNavHub.class, ctx.scope().own(new ViewNavHub(sessions)));
        return hud;
    }

    private static SkinService installTextAndSkins(
            ComponentContext ctx, SessionRegistry sessions, BackgroundIoExecutor io
    ) {
        SkinService skins = ctx.scope().own(new SkinService(sessions, io));
        ctx.register(SkinService.class, skins);
        ctx.register(PlaceholderService.class, ctx.scope().own(new PlaceholderService()));
        return skins;
    }
}

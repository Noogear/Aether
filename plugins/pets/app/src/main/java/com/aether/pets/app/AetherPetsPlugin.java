package com.aether.pets.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.skin.SkinService;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.permission.PermissionService;
import com.aether.gameplay.player.PlayerDataStore;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.pets.api.PetService;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.headless.PetAdminCommands;
import com.aether.pets.app.headless.PetCommandSupport;
import com.aether.pets.app.headless.PetEquipmentActions;
import com.aether.pets.app.headless.PetInteractionRouter;
import com.aether.pets.app.headless.PetMenuCoordinator;
import com.aether.pets.app.headless.PetPlaceholders;
import com.aether.pets.app.headless.PetPlayerCommands;
import com.aether.pets.app.pet.PetManagerImpl;
import com.aether.pets.app.pet.PetPack;
import com.aether.pets.app.storage.PetDatabaseCodec;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Entry point for {@code AetherPets}, assembling declarative config, localization,
 * database persistence, templates, actions, interactions, Brigadier commands, PAPI exports,
 * optional declarative views, and {@link PetService} atop {@code AetherLib}.
 */
public final class AetherPetsPlugin extends AetherPlugin {

    @Override
    protected List<Class<?>> requiredServices() {
        return List.of(
                SceneEngine.class, PlayerSpatialService.class, SkinService.class,
                ShardedEventLoopGroup.class, PlaceholderService.class, ItemRegistry.class,
                MenuRefreshBus.class, SessionRegistry.class, PlayerVisibilityService.class,
                PermissionService.class, CooldownStore.class, HudArbitrator.class
        );
    }

    @Override
    protected List<Object> components() {
        return List.of(new PetsRuntimeComponent());
    }

    private final class PetsRuntimeComponent implements ComponentLifecycle {

        private PetDatabaseCodec storage;
        private PetManagerImpl manager;
        private PetMenuCoordinator menus;
        private final AtomicReference<ConfigHandle<PetsConfig>> activeConfig = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicLong revisions = new java.util.concurrent.atomic.AtomicLong();

        @Override
        public void onStart(ComponentContext ctx) {
            var config = configuration();
            activeConfig.set(config);
            var store = startUserStore(ctx, config);
            manager = ctx.scope().own(new PetManagerImpl(AetherPetsPlugin.this, store, resolveServices(ctx)));
            menus = new PetMenuCoordinator(manager, ctx.find(ViewNavHub.class));
            publish(container().activeRevisionScope(), prepare(config), false);
            wireHeadless(ctx);
            ctx.scope().own(store.registerEvents(AetherPetsPlugin.this));
            manager.start();
            ctx.registerReloadable(new com.aether.core.kernel.Reloadable() {
                @Override public String reloadName() { return "pets"; }
                @Override public com.aether.core.kernel.StageId stage() { return com.aether.core.kernel.StageId.DOMAIN_CONTENT; }

                @Override public Prepared prepareReload(ResourceScope nextScope) {
                    var next = configuration();
                    var current = manager.configHandle().get();
                    if (!current.database().equals(next.get().database())
                            || !current.core().commands().equals(next.get().core().commands())) {
                        throw new IllegalArgumentException("Database and command changes require restart");
                    }
                    var candidate = prepare(next);
                    var previous = manager.currentPack();
                    return new Prepared() {
                        @Override public void commit() { publish(nextScope, candidate, true); }
                        @Override public void rollback() { bind(previous, true); }
                        @Override public void abort() { candidate.previews().close(); }
                        @Override public void afterCommit() { manager.retire(previous); }
                    };
                }
            });
            publishService(PetService.class, manager);
            manager.attachOnlinePlayers(Bukkit.getOnlinePlayers());
            getSLF4JLogger().info("AetherPets {} enabled (pets={}, actions={}, views={})",
                    getPluginMeta().getVersion(), manager.definitions().size(),
                    manager.actionCoordinator().actionIds().size(), menus.registeredViewIds().size());
        }

        private ConfigHandle<PetsConfig> configuration() {
            Path dir = getDataPath();
            return ConfigHandle.ofCodec("pets-config", dir.resolve("config.yml"), PetsConfig.codec(dir))
                    .defaultResource(() -> getResource("config.yml"))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING).build();
        }

        private PetPack prepare(ConfigHandle<PetsConfig> config) {
            long revision = revisions.incrementAndGet();
            boolean english = "en_US".equalsIgnoreCase(config.get().locale());
            String resource = english ? "lang/en_US.yml" : "lang/zh_CN.yml";
            var messages = MessageCatalog.builder("pets-lang", getDataPath().resolve(resource))
                    .defaultResource(() -> getResource(resource))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING).build();
            return manager.prepare(config, messages, menus.prepare(getDataPath(), config.get()), revision);
        }

        private void publish(ResourceScope targetScope, PetPack pack, boolean reload) {
            if (manager.closed() || pack.catalog().revision() != revisions.get()) {
                throw new IllegalStateException("Pet revision expired");
            }
            var cfg = pack.config().get();
            Locale locale = "en_US".equalsIgnoreCase(cfg.locale()) ? Locale.US : Locale.SIMPLIFIED_CHINESE;
            long period = cfg.runtime().performance().autoSaveIntervalMs();
            if (period > 0) targetScope.own(manager.userStore().enableAutoFlush(scheduler(), period));
            pack.messages().registerGlobalTranslations(Key.key("aether", "pets/" + pack.catalog().revision()),
                    "aether.pets", locale, targetScope);
            bind(pack, reload);
        }

        private void bind(PetPack pack, boolean reload) {
            activeConfig.set(pack.config());
            manager.publish(pack);
            if (reload) manager.placeholders().setExported("aetherpets", pack.config().get().core().hooks().placeholderApiEnabled());
        }

        private void wireHeadless(ComponentContext ctx) {
            PetEquipmentActions equipment = new PetEquipmentActions(manager, storage);
            PetInteractionRouter router = new PetInteractionRouter(manager, equipment, menus);
            manager.setInteractionSink(router::route);
            new PetPlaceholders(manager, manager.placeholders()).register(ctx.scope());
            PetCommandSupport support = new PetCommandSupport(manager, menus, equipment);
            PetPlayerCommands commands = new PetPlayerCommands(support, new PetAdminCommands(support));
            AetherBrigadier.register(AetherPetsPlugin.this, commands::register);
        }

        private static PetManagerImpl.Services resolveServices(ComponentContext ctx) {
            var loops = ctx.get(ShardedEventLoopGroup.class);
            var engine = new PetManagerImpl.EngineServices(
                    ctx.get(SceneEngine.class),
                    ctx.get(PlayerSpatialService.class),
                    ctx.get(SkinService.class),
                    loops,
                    ctx.get(PlaceholderService.class),
                    ctx.get(ItemRegistry.class),
                    java.util.stream.IntStream.range(0, loops.workerCount()).mapToObj(i -> new BoundedAStar3D()).toList(),
                    ctx.get(MenuRefreshBus.class),
                    ctx.get(SessionRegistry.class)
            );
            var gameplay = new PetManagerImpl.GameplayServices(
                    ctx.get(PlayerVisibilityService.class),
                    ctx.get(PermissionService.class),
                    ctx.get(CooldownStore.class)
            );
            return new PetManagerImpl.Services(engine, gameplay, ctx.get(HudArbitrator.class));
        }

        private PlayerDataStore<PetUserData> startUserStore(ComponentContext ctx, ConfigHandle<PetsConfig> config) {
            DatabaseConfig dbConfig = config.get().database();
            BackgroundIoExecutor io = createIoBulkhead("pets-db", Math.max(4, dbConfig.readPoolSize() + 2));
            DatabasePool pool = ctx.scope().own(new DatabasePool(dbConfig, io));
            storage = new PetDatabaseCodec(pool, () -> activeConfig.get().get().core().settings());
            storage.migrate();
            return ctx.scope().own(new PlayerDataStore<>(
                    storage, io, PlayerDataStore.Options.DEFAULT,
                    ex -> getSLF4JLogger().error("Pet player-data persistence error", ex)
            ));
        }

    }
}

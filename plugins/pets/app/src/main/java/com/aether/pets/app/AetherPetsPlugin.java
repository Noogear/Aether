package com.aether.pets.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.skin.SkinService;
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
import com.aether.pets.app.storage.PetDatabaseCodec;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thin V3 entry point for {@code AetherPets}, assembling declarative config, localization,
 * database persistence, templates, actions, interactions, Brigadier commands, PAPI exports,
 * optional declarative views, and {@link PetService} atop {@code AetherLib}.
 */
public final class AetherPetsPlugin extends AetherPlugin {

    private static final String SQLITE_PREFIX = "jdbc:sqlite:";

    @Override
    protected List<Object> components() {
        return List.of(new PetsRuntimeComponent());
    }

    private final class PetsRuntimeComponent implements ComponentLifecycle {

        @Override
        public void onStart(ComponentContext ctx) {
            Path dataDir = getDataPath();
            AtomicReference<@Nullable PetManagerImpl> managerRef = new AtomicReference<>();
            AtomicReference<@Nullable PetMenuCoordinator> menuRef = new AtomicReference<>();
            ConfigHandle<PetsConfig> config = buildConfigHandle(ctx, dataDir, managerRef, menuRef);
            PetsConfig current = config.get();
            MessageCatalog messages = startMessages(ctx, dataDir, current.locale());
            PlayerDataStore<PetUserData> userStore = startUserStore(ctx, config);
            PetManagerImpl manager = ctx.scope().own(
                    new PetManagerImpl(AetherPetsPlugin.this, config, userStore, resolveServices(), dataDir, messages)
            );
            managerRef.set(manager);
            ctx.registerReloadable(manager.templateHandle());
            ctx.registerReloadable(manager.actionHandle());
            wireHeadless(ctx, dataDir, manager, messages, menuRef);
            publishService(PetService.class, manager);
            manager.attachOnlinePlayers(Bukkit.getOnlinePlayers());
            getSLF4JLogger().info("AetherPets {} enabled (pets={}, actions={}, views={}, locale={}, db={}, menus={})",
                    getPluginMeta().getVersion(), manager.definitions().size(),
                    manager.actionCoordinator().actionIds().size(),
                    menuRef.get() != null ? menuRef.get().registeredViewIds().size() : 0,
                    current.locale(), current.database().dialect(), current.core().menus().enabled());
        }

        private ConfigHandle<PetsConfig> buildConfigHandle(
                ComponentContext ctx, Path dataDir,
                AtomicReference<@Nullable PetManagerImpl> managerRef,
                AtomicReference<@Nullable PetMenuCoordinator> menuRef
        ) {
            ConfigHandle<PetsConfig> config = ConfigHandle.ofCodec(
                            "pets-config", dataDir.resolve("config.yml"), PetsConfig.codec(dataDir))
                    .defaultResource(() -> getResource("config.yml"))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .onCommit(ignored -> {
                        PetManagerImpl active = managerRef.get();
                        if (active != null) {
                            active.onConfigReloaded();
                        }
                        PetMenuCoordinator menus = menuRef.get();
                        if (menus != null) {
                            menus.onConfigReloaded();
                        }
                    })
                    .build();
            ctx.registerReloadable(config);
            return config;
        }

        private void wireHeadless(
                ComponentContext ctx, Path dataDir, PetManagerImpl manager,
                MessageCatalog messages, AtomicReference<@Nullable PetMenuCoordinator> menuRef
        ) {
            PetMenuCoordinator menus = new PetMenuCoordinator(manager, dataDir, AetherServiceHub.find(ViewNavHub.class));
            menuRef.set(menus);
            ctx.registerReloadable(menus.directoryHandle());
            PetEquipmentActions equipActions = new PetEquipmentActions(manager, messages);
            PetInteractionRouter interactionRouter = new PetInteractionRouter(manager, equipActions, menus);
            manager.setInteractionSink(interactionRouter::onVirtualClick);
            new PetPlaceholders(manager, manager.placeholders(), messages).register(ctx.scope());
            PetCommandSupport cmdSupport = new PetCommandSupport(manager, messages, menus, equipActions);
            PetPlayerCommands playerCommands = new PetPlayerCommands(cmdSupport, new PetAdminCommands(cmdSupport));
            AetherBrigadier.register(AetherPetsPlugin.this, playerCommands::register);
        }

        private static PetManagerImpl.Services resolveServices() {
            var engine = new PetManagerImpl.EngineServices(
                    AetherServiceHub.require(SceneEngine.class),
                    AetherServiceHub.require(PlayerSpatialService.class),
                    AetherServiceHub.require(SkinService.class),
                    AetherServiceHub.require(ShardedEventLoopGroup.class),
                    AetherServiceHub.require(PlaceholderService.class),
                    AetherServiceHub.require(ItemRegistry.class),
                    AetherServiceHub.require(ParticleFx.class),
                    AetherServiceHub.require(MenuRefreshBus.class)
            );
            var gameplay = new PetManagerImpl.GameplayServices(
                    AetherServiceHub.require(PlayerVisibilityService.class),
                    AetherServiceHub.require(PermissionService.class),
                    AetherServiceHub.require(CooldownStore.class)
            );
            return new PetManagerImpl.Services(engine, gameplay, AetherServiceHub.require(HudArbitrator.class));
        }

        private MessageCatalog startMessages(ComponentContext ctx, Path dataDir, String localeName) {
            boolean english = "en_US".equalsIgnoreCase(localeName);
            String resourcePath = english ? "lang/en_US.yml" : "lang/zh_CN.yml";
            Locale locale = english ? Locale.US : Locale.SIMPLIFIED_CHINESE;
            MessageCatalog messages = MessageCatalog.builder("pets-lang", dataDir.resolve(resourcePath))
                    .defaultResource(() -> getResource(resourcePath))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .build();
            messages.registerGlobalTranslations(Key.key("aether", "pets"), "aether.pets", locale, ctx.scope());
            ctx.registerReloadable(messages);
            return messages;
        }

        private PlayerDataStore<PetUserData> startUserStore(ComponentContext ctx, ConfigHandle<PetsConfig> config) {
            DatabaseConfig dbConfig = config.get().database();
            ensureSqliteDirectory(dbConfig);
            BackgroundIoExecutor io = createIoBulkhead("pets-db", Math.max(4, dbConfig.readPoolSize() + 2));
            DatabasePool pool = ctx.scope().own(new DatabasePool(dbConfig, io));
            PetDatabaseCodec.migrate(pool);
            PetDatabaseCodec codec = new PetDatabaseCodec(pool, () -> config.get().core().settings());
            PlayerDataStore<PetUserData> store = ctx.scope().own(new PlayerDataStore<>(
                    codec, io, PlayerDataStore.Options.DEFAULT,
                    ex -> getSLF4JLogger().error("Pet player-data persistence error", ex)
            ));
            ctx.scope().own(store.registerEvents(AetherPetsPlugin.this));
            long autoSaveMs = config.get().runtime().performance().autoSaveIntervalMs();
            if (autoSaveMs > 0L) {
                ctx.scope().own(store.enableAutoFlush(scheduler(), autoSaveMs));
            }
            return store;
        }

        private static void ensureSqliteDirectory(DatabaseConfig dbConfig) {
            if (dbConfig.dialect() != SqlDialect.SQLITE) {
                return;
            }
            String url = dbConfig.jdbcUrl();
            if (!url.startsWith(SQLITE_PREFIX)) {
                return;
            }
            Path dbPath = Path.of(url.substring(SQLITE_PREFIX.length()));
            Path parent = dbPath.getParent();
            if (parent != null) {
                try {
                    Files.createDirectories(parent);
                } catch (IOException ex) {
                    throw new UncheckedIOException("Failed creating SQLite directory: " + parent, ex);
                }
            }
        }
    }
}

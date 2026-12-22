package com.aether.pets.app.pet;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.registry.TypeRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.permission.PermissionCatalogCache;
import com.aether.gameplay.permission.PermissionService;
import com.aether.gameplay.player.PlayerDataStore;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetInteractionHandler;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetService;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionCoordinator;
import com.aether.pets.app.action.PetPreviewController;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.appearance.PetTemplateLoader.PetCatalog;
import com.aether.pets.app.config.PetsConfig;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Coordinates pet template packs, action catalogs, previews, live {@link ActivePetImpl} lifecycles,
 * shared visibility filtering, mirror-skin sync, refresh topics, and persistence via {@code AetherLib}.
 */
public final class PetManagerImpl implements PetService, AutoCloseable {

    /** Engine-layer services resolved from {@code AetherServiceHub}. */
    public record EngineServices(
            SceneEngine scenes, PlayerSpatialService spatial, SkinService skins,
            ShardedEventLoopGroup loops, PlaceholderService placeholders, ItemRegistry items,
            ParticleFx particles, MenuRefreshBus refreshBus
    ) {}

    /** Gameplay-layer services resolved from {@code AetherServiceHub}. */
    public record GameplayServices(
            PlayerVisibilityService visibility, PermissionService permissions, CooldownStore cooldowns
    ) {}

    /** Grouped shared V3 platform services injected into {@link PetManagerImpl}. */
    public record Services(EngineServices engine, GameplayServices gameplay, HudArbitrator hud) {}

    private final AetherPlugin owner;
    private final ConfigHandle<PetsConfig> config;
    private final PlayerDataStore<PetUserData> userStore;
    private final EngineServices engine;
    private final GameplayServices gameplay;
    private final PetEquipmentController equipment = new PetEquipmentController();
    private final PetVisibilityPolicy visibilityPolicy;
    private final PermissionCatalogCache<PetDefinition> unlockedCache;
    private final TypeRegistry<PetAction> actions = new TypeRegistry<>();
    private final TypeRegistry<PetInteractionHandler> interactions = new TypeRegistry<>();
    private final ActionCoordinator actionCoordinator;
    private final PetPreviewController previewController;
    private final ConcurrentHashMap<UUID, ActivePetImpl> activePets = new ConcurrentHashMap<>();
    private final AtomicLong catalogRevision = new AtomicLong(0L);
    private final PetLifecycleListener listener = new PetLifecycleListener(this);
    private final ConfigDirectoryHandle<YamlSection> packHandle;
    private final ResourceScope.Registration visSub;
    private final ResourceScope.Registration skinSub;

    private volatile PetCatalog catalog = new PetCatalog(Map.of(), List.of(), 0L);
    private volatile PetAppearanceCompiler.CompiledPatchSet patches = PetAppearanceCompiler.CompiledPatchSet.EMPTY;
    private volatile @Nullable BiConsumer<UUID, VirtualInteraction> interactionSink;
    private volatile boolean closed;

    public PetManagerImpl(
            AetherPlugin owner, ConfigHandle<PetsConfig> config, PlayerDataStore<PetUserData> userStore,
            Services services, Path dataDir, MessageCatalog messages
    ) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.config = Objects.requireNonNull(config, "config");
        this.userStore = Objects.requireNonNull(userStore, "userStore");
        this.engine = Objects.requireNonNull(services, "services").engine();
        this.gameplay = services.gameplay();
        this.visibilityPolicy = new PetVisibilityPolicy(gameplay.visibility(), gameplay.cooldowns());
        this.unlockedCache = gameplay.permissions().createCatalogCache();
        this.actionCoordinator = new ActionCoordinator(owner, dataDir, actions);
        this.previewController = new PetPreviewController(
                new PetPreviewController.Deps(engine.scenes(), engine.spatial(), engine.items(),
                        engine.loops(), actionCoordinator, services.hud(), config::get),
                messages
        );
        this.packHandle = ConfigDirectoryHandle.<YamlSection>builder("pets-templates", dataDir.resolve("pets"), (id, root, diag) -> root)
                .defaultFile("mobs.yml", () -> owner.getResource("pets/mobs.yml"))
                .defaultFile("cosmetics.yml", () -> owner.getResource("pets/cosmetics.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.SKIP_INVALID)
                .onCommit(this::rebuildCatalog)
                .build();
        rebuildCatalog(packHandle.get());
        this.visSub = gameplay.visibility().onVisibilityChanged(this::refreshActiveVisibility);
        this.skinSub = engine.skins().addChangeListener(this::onSkinChanged);
        owner.getServer().getPluginManager().registerEvents(listener, owner);
    }

    public ConfigDirectoryHandle<YamlSection> templateHandle() { return packHandle; }
    public ConfigDirectoryHandle<YamlSection> actionHandle() { return actionCoordinator.directoryHandle(); }
    public ActionCoordinator actionCoordinator() { return actionCoordinator; }
    public PetPreviewController previewController() { return previewController; }
    public PetEquipmentController equipmentController() { return equipment; }
    public PlayerDataStore<PetUserData> userStore() { return userStore; }
    public ConfigHandle<PetsConfig> configHandle() { return config; }
    public CooldownStore cooldowns() { return gameplay.cooldowns(); }
    public ItemRegistry items() { return engine.items(); }
    public SkinService skins() { return engine.skins(); }
    public PlaceholderService placeholders() { return engine.placeholders(); }
    public MenuRefreshBus refreshBus() { return engine.refreshBus(); }
    public AetherPlugin plugin() { return owner; }
    public PetCatalog catalog() { return catalog; }
    public List<PetInteractionHandler> interactionHandlers() { return interactions.values(); }
    public void setInteractionSink(@Nullable BiConsumer<UUID, VirtualInteraction> sink) { this.interactionSink = sink; }

    public static Key playerRefreshTopic(UUID playerId) {
        return Key.key("aetherpets", "player/" + playerId);
    }

    public void onConfigReloaded() { rebuildCatalog(packHandle.get()); }

    public void attachOnlinePlayers(Collection<? extends Player> players) {
        for (Player player : players) {
            handleJoin(player);
        }
    }

    @Override
    public Optional<PetDefinition> definition(String petId) {
        CompiledPetTemplate tpl = catalog.find(petId);
        return tpl != null ? Optional.of(tpl.definition()) : Optional.empty();
    }

    @Override public Collection<PetDefinition> definitions() { return catalog.definitions(); }

    @Override
    public List<PetDefinition> unlockedDefinitions(Player player) {
        PetCatalog snap = this.catalog;
        return unlockedCache.getOrFilter(player, snap.revision(), snap.definitions(), PetDefinition::permission);
    }

    @Override public Optional<ActivePet> activePet(UUID ownerUuid) { return Optional.ofNullable(activePets.get(ownerUuid)); }
    @Override public Collection<ActivePet> activePets() { return List.copyOf(activePets.values()); }
    @Override public Optional<PetUserData> userData(UUID ownerUuid) { return Optional.ofNullable(userStore.getCached(ownerUuid)); }

    @Override
    public CompletableFuture<Boolean> switchPet(Player player, String petId) {
        CompiledPetTemplate target = catalog.find(petId);
        if (target == null) {
            return CompletableFuture.completedFuture(false);
        }
        UUID uid = player.getUniqueId();
        PetUserData prevData = userStore.getCached(uid);
        if (prevData != null) {
            CompiledPetTemplate prevTpl = catalog.find(prevData.selectedPetId());
            if (prevTpl != null && !new PetEvents.Switch(player, prevTpl.definition(), target.definition()).callEvent()) {
                return CompletableFuture.completedFuture(false);
            }
        }
        return userStore.mutateAsync(uid, player.getName(), data -> data.withSelectedPet(target.definition().id()))
                .thenApply(updated -> {
                    publishRefresh(uid);
                    owner.scheduler().runOnEntity(player, () -> {
                        if (updated.enabled()) {
                            spawnPetNow(player, target, updated);
                        } else {
                            despawnPet(uid);
                        }
                    }, null);
                    return true;
                });
    }

    @Override
    public void setEnabled(Player player, boolean enabled) {
        mutatePlayer(player, data -> data.withEnabled(enabled), updated -> {
            if (enabled) {
                spawnForPlayerIfAllowed(player, updated);
            } else {
                despawnPet(player.getUniqueId());
            }
        });
    }

    @Override
    public void setMode(Player player, PetMode mode) {
        Objects.requireNonNull(mode, "mode");
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> data.withMode(mode), updated -> {
            ActivePetImpl active = activePets.get(uid);
            if (active != null) {
                engine.loops().executeFor(uid, () -> {
                    active.applyMode(mode);
                    active.refreshVisibility();
                });
            }
        });
    }

    @Override
    public void setNickname(Player player, @Nullable String nickname) {
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> {
            PetUserData next = data.withNickname(nickname);
            return (nickname != null && !nickname.isBlank() && config.get().core().settings().autoShowNametagOnRename())
                    ? next.withNicknameVisible(true) : next;
        }, updated -> {
            ActivePetImpl active = activePets.get(uid);
            if (active != null) {
                active.updateNametagState(updated.nickname(), updated.nicknameVisible(), player);
            }
        });
    }

    @Override
    public void setNicknameVisible(Player player, boolean visible) {
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> data.withNicknameVisible(visible), updated -> {
            ActivePetImpl active = activePets.get(uid);
            if (active != null) {
                active.updateNametagState(updated.nickname(), visible, player);
            }
        });
    }

    @Override
    public void setRandomOnRespawn(Player player, boolean random) {
        mutatePlayer(player, data -> data.withRandomOnRespawn(random), ignored -> {});
    }

    @Override
    public void setHideOthers(Player player, boolean hideOthers) {
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> data.withHideOthers(hideOthers), updated -> {
            visibilityPolicy.setHideOthers(uid, hideOthers);
            for (ActivePetImpl pet : activePets.values()) {
                pet.refreshVisibility();
            }
        });
    }

    /** Applies a scoped equipment update and refreshes the owner's live pet if active. */
    public void updateEquipment(
            Player player, String petId, UnaryOperator<PetUserData> mutator
    ) {
        UUID uid = player.getUniqueId();
        mutatePlayer(player, mutator, updated -> {
            ActivePetImpl active = activePets.get(uid);
            if (active != null && active.definition().id().equalsIgnoreCase(petId)) {
                var resolved = equipment.resolve(active.templateRef(), updated, player, engine.items());
                engine.loops().executeFor(uid, () -> active.applyEquipment(resolved));
            }
        });
    }

    /** Restores a player's active pet after closing any running preview pedestal. */
    public void restoreFromPreview(Player player) {
        previewController.clearPreview(player.getUniqueId());
        PetUserData data = userStore.getCached(player.getUniqueId());
        if (data != null && data.enabled()) {
            spawnForPlayerIfAllowed(player, data);
        }
    }

    @Override
    public void despawnPet(UUID ownerUuid) {
        ActivePetImpl removed = activePets.remove(ownerUuid);
        if (removed == null) {
            return;
        }
        removed.close();
        if (Bukkit.getServer() == null || closed) {
            return;
        }
        if (owner.scheduler().isTickThread()) {
            new PetEvents.Despawn(removed).callEvent();
        } else {
            owner.scheduler().runGlobal(() -> new PetEvents.Despawn(removed).callEvent());
        }
    }

    @Override
    public ResourceScope.Registration registerAction(PetAction action) {
        Objects.requireNonNull(action, "action");
        return actions.register(action.id(), action, "pets", TypeRegistry.DEFAULT_PRIORITY, List.of());
    }

    @Override
    public ResourceScope.Registration registerInteraction(PetInteractionHandler handler) {
        Objects.requireNonNull(handler, "handler");
        return interactions.register(handler.id(), handler, "pets", handler.priority(), List.of());
    }

    @Override public void reload() { owner.reloadComponentsAsync(); }

    @Override
    public void close() {
        this.closed = true;
        HandlerList.unregisterAll(listener);
        previewController.close();
        visSub.close();
        skinSub.close();
        unlockedCache.close();
        for (UUID uid : List.copyOf(activePets.keySet())) {
            despawnPet(uid);
        }
        visibilityPolicy.clearLocalState();
    }

    /** Exposes the live internal pet handle for package/headless coordinators. */
    public @Nullable ActivePetImpl livePet(UUID ownerUuid) { return activePets.get(ownerUuid); }

    private void publishRefresh(UUID uid) {
        engine.refreshBus().publish(playerRefreshTopic(uid));
    }

    private void rebuildCatalog(Map<String, YamlSection> fileSections) {
        long rev = catalogRevision.incrementAndGet();
        ConfigDiagnostics diag = new ConfigDiagnostics();
        PetCatalog nextCatalog = PetTemplateLoader.compilePack(fileSections, config.get(), rev, diag);
        if (!diag.isEmpty()) {
            owner.getSLF4JLogger().warn("Pet template diagnostics:\n{}", diag.formatReport());
        }
        this.catalog = nextCatalog;
        unlockedCache.invalidateAll();
        List<World> worlds = Bukkit.getServer() != null ? Bukkit.getWorlds() : List.of();
        PetAppearanceCompiler.compileCatalogAsync(
                owner.scheduler(), worlds.isEmpty() ? null : worlds.getFirst(), nextCatalog,
                msg -> owner.getSLF4JLogger().warn("Pet appearance compile warning: {}", msg)
        ).thenAccept(compiled -> {
            if (this.catalog.revision() != rev) {
                return;
            }
            this.patches = compiled;
            if (!activePets.isEmpty()) {
                refreshAllActivePets();
            }
        });
    }

    private void refreshAllActivePets() {
        if (Bukkit.getServer() == null) {
            return;
        }
        for (UUID uid : List.copyOf(activePets.keySet())) {
            Player player = Bukkit.getPlayer(uid);
            PetUserData data = userStore.getCached(uid);
            if (player != null && player.isOnline() && data != null) {
                owner.scheduler().runOnEntity(player, () -> spawnForPlayerIfAllowed(player, data), null);
            }
        }
    }

    void mutatePlayer(Player player, UnaryOperator<PetUserData> mutator, Consumer<PetUserData> after) {
        UUID uid = player.getUniqueId();
        if (userStore.getCached(uid) != null) {
            PetUserData updated = userStore.mutateLoaded(uid, mutator);
            publishRefresh(uid);
            after.accept(updated);
            return;
        }
        userStore.mutateAsync(uid, player.getName(), mutator).thenAccept(updated -> {
            publishRefresh(uid);
            owner.scheduler().runOnEntity(player, () -> after.accept(updated), null);
        });
    }

    PetVisibilityPolicy visibilityPolicy() { return visibilityPolicy; }

    void handleJoin(Player player) {
        visibilityPolicy.updateGameMode(player.getUniqueId(), player.getGameMode());
        userStore.loadAsync(player.getUniqueId(), player.getName()).thenAccept(data -> {
            if (data.hideOthers()) {
                visibilityPolicy.setHideOthers(player.getUniqueId(), true);
            }
            owner.scheduler().runOnEntity(player, () -> spawnForPlayerIfAllowed(player, data), null);
        });
    }

    void handleQuit(UUID uid) {
        previewController.clearPreview(uid);
        visibilityPolicy.forgetPlayer(uid);
        despawnPet(uid);
    }

    void refreshActiveVisibility(UUID uid) {
        ActivePetImpl p = activePets.get(uid);
        if (p != null) {
            p.refreshVisibility();
        }
    }

    void withLive(UUID uid, Consumer<ActivePetImpl> action) {
        ActivePetImpl p = activePets.get(uid);
        if (p != null) {
            action.accept(p);
        }
    }

    void spawnForPlayerIfAllowed(Player player, PetUserData data) {
        if (!data.enabled() || !config.get().core().settings().worldFilter().isWorldAllowed(player.getWorld().getName())) {
            despawnPet(player.getUniqueId());
            return;
        }
        CompiledPetTemplate tpl = catalog.find(data.selectedPetId());
        if (tpl == null) {
            tpl = catalog.find(config.get().core().settings().defaultPet());
        }
        if (tpl != null) {
            spawnPetNow(player, tpl, data);
        }
    }

    private void spawnPetNow(Player player, CompiledPetTemplate tpl, PetUserData data) {
        UUID uid = player.getUniqueId();
        despawnPet(uid);
        ActivePetImpl pet = PetSceneFactory.spawnActive(
                player, tpl, data, config.get(), engine, equipment, patches,
                actionCoordinator, owner.scheduler(), interactionSink
        );
        pet.scene().setVisibilityFilter(visibilityPolicy.buildFilter(uid, pet::mode, config::get));
        activePets.put(uid, pet);
        pet.bindTick(engine.loops());
        PetSceneFactory.resolveDeferredSkinAsync(engine.skins(), engine.loops(), pet, tpl, player);
        new PetEvents.Spawn(player, pet).callEvent();
    }

    private void onSkinChanged(UUID playerId, ResolvedSkin skin) {
        ActivePetImpl pet = activePets.get(playerId);
        if (pet != null && pet.templateRef().skinSource() instanceof SkinSource.Mirror) {
            engine.loops().executeFor(playerId, () -> pet.applyLiveSkin(skin));
        }
    }
}

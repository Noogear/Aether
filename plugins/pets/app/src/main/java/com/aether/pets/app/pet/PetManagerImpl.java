package com.aether.pets.app.pet;

import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import com.aether.core.config.ConfigHandle;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneBudgetPolicy;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.MessageBundle;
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
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.appearance.PetTemplateLoader.PetCatalog;
import com.aether.pets.app.config.PetsConfig;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Coordinates pet template packs, action catalogs, previews, live {@link ActivePetImpl} lifecycles,
 * shared visibility filtering, mirror-skin sync, refresh topics, and persistence via {@code AetherLib}.
 */
public final class PetManagerImpl implements PetService, AutoCloseable {

    /** Scene budget group identifier limiting simultaneous third-party pets rendered per viewer. */
    public static final String PET_BUDGET_GROUP = "aetherpets:pet";

    /** Engine-layer services resolved from AetherLib. */
    public record EngineServices(
            SceneEngine scenes, PlayerSpatialService spatial, SkinService skins,
            ShardedEventLoopGroup loops, PlaceholderService placeholders, ItemRegistry items,
            List<BoundedAStar3D> searches, MenuRefreshBus refreshBus, SessionRegistry sessions
    ) {}

    /** Gameplay-layer services resolved from AetherLib. */
    public record GameplayServices(
            PlayerVisibilityService visibility, PermissionService permissions, CooldownStore cooldowns
    ) {}

    /** Grouped shared platform services injected into {@link PetManagerImpl}. */
    public record Services(EngineServices engine, GameplayServices gameplay, HudArbitrator hud) {}

    private final AetherPlugin owner;
    private volatile PetPack pack;
    private final Services services;
    private final PlayerDataStore<PetUserData> userStore;
    private final EngineServices engine;
    private final GameplayServices gameplay;
    private final PetVisibilityPolicy visibilityPolicy;
    private final PermissionCatalogCache<PetDefinition> unlockedCache;
    private final AetherRegistry<AppearanceFactory> appearances = AetherRegistry.create("pet_appearances");
    private final AetherRegistry<PetAction.Factory> actions = AetherRegistry.create("pet_actions");
    private final AetherRegistry<PetInteractionHandler> interactions = AetherRegistry.create("pet_interactions");
    private final SessionRegistry sessions;
    private final SessionKey<PetSessionState> sessionKey;
    private final SessionKey<PetPreviewController.PreviewSlot> previewSlot;
    private final PetLifecycleListener listener = new PetLifecycleListener(this);
    private final ResourceScope subscriptions;
    private final MessageBundle messages;
    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();

    private volatile @Nullable Function<UUID, VirtualInteraction.EntityRoute> interactionSink;
    private volatile boolean closed;

    public PetManagerImpl(
            AetherPlugin owner, PlayerDataStore<PetUserData> userStore, Services services, MessageBundle messages
    ) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.services = services;
        this.messages = messages;
        this.userStore = Objects.requireNonNull(userStore, "userStore");
        this.engine = Objects.requireNonNull(services, "services").engine();
        this.gameplay = services.gameplay();
        this.sessions = Objects.requireNonNull(engine.sessions(), "sessions");
        this.subscriptions = new ResourceScope(t -> owner.getSLF4JLogger().error("Pets cleanup", t));
        this.sessionKey = sessions.keys().register("aetherpets:pet_session", s -> new PetSessionState(s.playerId()), this::onSessionDetached, false, subscriptions);
        this.previewSlot = sessions.keys().register("aetherpets:preview_session", null, PetPreviewController.PreviewSlot::close, false, subscriptions);
        this.visibilityPolicy = new PetVisibilityPolicy(gameplay.visibility(), gameplay.cooldowns(), sessions, sessionKey);
        this.unlockedCache = gameplay.permissions().createCatalogCache();
    }

    /** Activates platform listeners and event subscriptions once initial pack and handlers are ready. */
    public void start() {
        if (closed || !started.compareAndSet(false, true)) return;
        userStore.attachSessions(sessions, subscriptions);
        subscriptions.own(sessions.addListener(new SessionListener() {
            @Override public void onJoin(AetherSession session, Player player) { listener.handleJoin(player); }
            @Override public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID prev, UUID next) {
                listener.handleWorldChange(player);
            }
        }));
        subscriptions.own(gameplay.visibility().onVisibilityChanged(this::refreshActiveVisibility));
        subscriptions.own(engine.skins().addChangeListener(this::onSkinChanged));
        subscriptions.own(engine.spatial().onScaleChanged(listener::dimensionsChanged));
        subscriptions.own(engine.items().onContentChange(listener::itemsChanged));
        subscriptions.own(gameplay.permissions().onUserChanged(listener::permissionsChanged));
        owner.getServer().getPluginManager().registerEvents(listener, owner);
    }

    public PetPack prepare(ConfigHandle<PetsConfig> config,
                           com.aether.engine.ui.view.core.ViewCatalog views, long revision) {
        return PetPack.load(owner, config, services, messages, views, actions, appearances, revision, previewSlot);
    }

    public PetPack currentPack() { return pack; }

    public void publish(PetPack next) {
        if (closed) throw new IllegalStateException("Pets closed");
        pack = next;
        syncSceneBudget(next.config().get().runtime().performance().crowd().maxVisibleOtherPets());
        unlockedCache.invalidateAll();
    }

    public void retire(PetPack previous) {
        previous.previews().close();
        owner.scheduler().runGlobal(listener::refreshOnline);
    }

    private void syncSceneBudget(int maxVisibleOtherPets) {
        if (maxVisibleOtherPets > 0) {
            engine.scenes().setBudgetPolicy(PET_BUDGET_GROUP, new SceneBudgetPolicy(maxVisibleOtherPets, true));
        } else {
            engine.scenes().clearBudgetPolicy(PET_BUDGET_GROUP);
        }
    }

    public ActionCoordinator actionCoordinator() { return pack.actions(); }
    public PetPreviewController previewController() { return pack.previews(); }
    public PetEquipmentController equipmentController() { return pack.equipment(); }
    public PlayerDataStore<PetUserData> userStore() { return userStore; }
    public ConfigHandle<PetsConfig> configHandle() { return pack.config(); }
    public MessageBundle messages() { return messages; }

    public void send(CommandSender sender, boolean silent, String key, TagResolver... tags) {
        if (!silent) owner.scheduler().replies(sender).execute(() -> messages.send(sender, key, tags));
    }
    public com.aether.engine.ui.view.core.ViewCatalog views() { return pack.views(); }
    public CooldownStore cooldowns() { return gameplay.cooldowns(); }
    public PermissionService permissions() { return gameplay.permissions(); }
    public ItemRegistry items() { return engine.items(); }
    public SkinService skins() { return engine.skins(); }
    public PlaceholderService placeholders() { return engine.placeholders(); }
    public MenuRefreshBus refreshBus() { return engine.refreshBus(); }
    public AetherPlugin plugin() { return owner; }
    public PetCatalog catalog() { return pack.catalog(); }
    public PetMode effectiveMode(UUID id) { return pack.mode(userStore.getCached(id)); }
    public List<PetInteractionHandler> interactionHandlers() { return interactions.values(); }
    public void setInteractionSink(@Nullable Function<UUID, VirtualInteraction.EntityRoute> sink) { this.interactionSink = sink; }

    public static final Key ITEM_REFRESH = Key.key("aetherpets", "items");

    public static Key playerRefreshTopic(UUID playerId) {
        return Key.key("aetherpets", "player/" + playerId);
    }

    public void attachOnlinePlayers(Collection<? extends Player> players) {
        for (Player player : players) {
            owner.scheduler().runOnEntity(player, () -> listener.handleJoin(player), null);
        }
    }

    @Override
    public Optional<PetDefinition> definition(String petId) {
        CompiledPetTemplate tpl = catalog().find(petId);
        return tpl != null ? Optional.of(tpl.definition()) : Optional.empty();
    }

    @Override public Collection<PetDefinition> definitions() { return catalog().definitions(); }

    @Override
    public List<PetDefinition> unlockedDefinitions(Player player) {
        PetCatalog snap = catalog();
        return unlockedCache.getOrFilter(player, snap.revision(), snap.definitions(), PetDefinition::permission);
    }

    @Override public Optional<ActivePet> activePet(UUID ownerUuid) { return Optional.ofNullable(livePet(ownerUuid)); }

    public int activeCount() { return PetSessionState.activeCount(sessions, sessionKey); }

    List<ActivePetImpl> liveInstances() { return PetSessionState.liveInstances(sessions, sessionKey); }

    @Override public Collection<ActivePet> activePets() { return List.copyOf(liveInstances()); }
    @Override public Optional<PetUserData> userData(UUID ownerUuid) { return Optional.ofNullable(userStore.getCached(ownerUuid)); }

    @Override
    public CompletableFuture<Boolean> switchPet(Player player, String petId) {
        return request(player, petId, true);
    }

    @Override
    public CompletableFuture<Boolean> setEnabled(Player player, boolean enabled) {
        return request(player, null, enabled);
    }

    private CompletableFuture<Boolean> request(Player player, @Nullable String id, boolean enabled) {
        UUID uid = player.getUniqueId();
        PetCatalog expected = catalog();
        return owner.scheduler().supplyOnEntity(player, () -> {
            PetUserData data = userStore.getOnline(uid);
            if (closed || expected != catalog() || !player.isOnline() || data == null) return false;
            if (enabled) return listener.summon(player, data, id, false);
            userStore.mutateLoaded(uid, cur -> cur.withEnabled(false));
            despawnPet(uid);
            publishRefresh(uid);
            return true;
        }).exceptionally(error -> {
            owner.getSLF4JLogger().error("Pet selection failed for {}", uid, error);
            return false;
        });
    }

    @Override
    public void setMode(Player player, PetMode mode) {
        Objects.requireNonNull(mode, "mode");
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> data.withMode(mode), ignored -> withLive(uid, pet -> pet.requestMode(mode)));
    }

    @Override
    public void setNickname(Player player, @Nullable String nickname) {
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> {
            PetUserData next = data.withNickname(nickname);
            return (nickname != null && !nickname.isBlank() && configHandle().get().core().settings().autoShowNametagOnRename())
                    ? next.withNicknameVisible(true) : next;
        }, updated -> publishName(player, uid, updated));
    }

    @Override
    public void setNicknameVisible(Player player, boolean visible) {
        UUID uid = player.getUniqueId();
        mutatePlayer(player, data -> data.withNicknameVisible(visible), updated -> publishName(player, uid, updated));
    }

    private void publishName(Player player, UUID uid, PetUserData data) {
        ActivePetImpl active = livePet(uid);
        if (active != null) active.updateNametagState(data.nickname(), data.nicknameVisible(), player);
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
            engine.scenes().refreshViewer(uid);
        });
    }

    /** Applies a scoped equipment update and refreshes the owner's live pet if active. */
    public void refreshEquipment(Player player, String petId) {
        UUID uid = player.getUniqueId();
        publishRefresh(uid);
        refreshModel(player, petId);
    }

    void refreshModel(Player player, String petId) {
        UUID uid = player.getUniqueId();
        ActivePetImpl active = livePet(uid);
        if (active != null && active.definition().id().equalsIgnoreCase(petId)) {
            var resolved = equipmentController().resolve(active.templateRef(), userStore.getCached(uid), player, engine.items());
            active.requestEquipment(resolved);
        }
    }

    public void restoreFromPreview(Player player) {
        UUID uid = player.getUniqueId();
        previewController().clearPreview(uid);
        if (livePet(uid) != null) return;
        owner.scheduler().runOnEntity(player, () -> {
            PetUserData data = userStore.getOnline(uid);
            if (!closed && player.isOnline() && livePet(uid) == null && data != null && data.enabled()) {
                spawnForPlayerIfAllowed(player, data);
            }
        }, null);
    }

    @Override
    public void despawnPet(UUID ownerUuid) {
        PetSessionState st = findSessionState(ownerUuid);
        ActivePetImpl removed = st != null ? st.activePet.getAndSet(null) : null;
        if (removed == null) return;
        removed.close();
        if (!closed && Bukkit.getServer() != null) listener.notifyDespawn(removed);
    }

    @Override
    public ResourceScope.Registration registerAction(PetAction.Factory action) {
        Objects.requireNonNull(action, "action");
        return actions.register(action.id(), action, "pets", AetherRegistry.DEFAULT_PRIORITY, List.of());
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
        if (pack != null) previewController().close();
        engine.scenes().clearBudgetPolicy(PET_BUDGET_GROUP);
        subscriptions.close();
        unlockedCache.close();
    }

    /** Exposes the live internal pet handle for package/headless coordinators. */
    public @Nullable ActivePetImpl livePet(UUID ownerUuid) { return PetSessionState.livePet(sessions, sessionKey, ownerUuid); }

    @Nullable PetSessionState findSessionState(UUID ownerUuid) { return PetSessionState.findState(sessions, sessionKey, ownerUuid); }

    @Nullable PetSessionState sessionState(UUID ownerUuid) {
        AetherSession s = sessions.findOrAttachSynthetic(ownerUuid);
        return s != null ? s.getOrCreate(sessionKey) : null;
    }

    private void onSessionDetached(PetSessionState state) {
        ActivePetImpl pet = PetSessionState.detachState(state, gameplay.cooldowns());
        if (pet != null) {
            pet.close();
            if (!closed && Bukkit.getServer() != null) listener.notifyDespawn(pet);
        }
    }

    void publishRefresh(UUID uid) {
        engine.refreshBus().publish(playerRefreshTopic(uid));
    }

    void mutatePlayer(Player player, UnaryOperator<PetUserData> mutator, Consumer<PetUserData> after) {
        UUID uid = player.getUniqueId();
        owner.scheduler().runOnEntity(player, () -> {
            var before = userStore.getOnline(uid);
            if (closed || !player.isOnline() || before == null) return;
            PetUserData updated = userStore.mutateLoaded(uid, mutator);
            if (before == updated) return;
            publishRefresh(uid);
            after.accept(updated);
        }, null);
    }

    public boolean closed() { return closed; }

    PetVisibilityPolicy visibilityPolicy() { return visibilityPolicy; }

    void refreshActiveVisibility(UUID uid) {
        ActivePetImpl p = livePet(uid);
        if (p != null) {
            p.refreshVisibility();
        }
    }

    void withLive(UUID uid, Consumer<ActivePetImpl> action) {
        ActivePetImpl p = livePet(uid);
        if (p != null) {
            action.accept(p);
        }
    }

    void spawnForPlayerIfAllowed(Player player, PetUserData data) {
        if (!closed && data == userStore.getOnline(player.getUniqueId())) listener.summon(player, data, null, true);
    }

    void spawnPetNow(Player player, CompiledPetTemplate tpl, PetUserData data) {
        UUID uid = player.getUniqueId();
        PetPack snapshot = pack;
        if (closed || snapshot.catalog().find(tpl.definition().id()) != tpl) throw new IllegalStateException("Stale template");
        ActivePetImpl pet = PetSceneFactory.spawnActive(
                player, tpl, data, snapshot, engine, owner.scheduler(), interactionSink
        );
        try {
            if (closed) {
                pet.close();
                return;
            }
            if (userStore.getOnline(uid) != data) userStore.mutateLoaded(uid, current -> current.withSelectedPet(data.selectedPetId()));
        } catch (RuntimeException | Error failure) {
            pet.close();
            throw failure;
        }
        despawnPet(uid);
        PetSessionState st = sessionState(uid);
        if (closed || st == null) {
            pet.close();
            return;
        }
        if (!st.activePet.compareAndSet(null, pet) || closed || findSessionState(uid) != st) {
            st.activePet.compareAndSet(pet, null);
            pet.close();
            return;
        }
        var filter = visibilityPolicy.buildFilter(uid, pet::mode, () -> configHandle().get());
        if (!pet.bindTick(filter)) {
            st.activePet.compareAndSet(pet, null);
            pet.close();
            throw new IllegalStateException("Pet shard stopped");
        }
        PetSceneFactory.resolveDeferredSkinAsync(engine.skins(), pet, tpl, player);
        new PetEvents.Spawn(player, pet).callEvent();
    }

    private void onSkinChanged(UUID playerId, ResolvedSkin skin) {
        publishRefresh(playerId);
        ActivePetImpl pet = livePet(playerId);
        if (pet != null && pet.templateRef().skinSource() instanceof SkinSource.Mirror) {
            pet.requestSkin(skin);
        }
    }

    void refreshViewer(UUID viewer) { engine.scenes().refreshViewer(viewer); }

    @Override
    public ResourceScope.Registration registerAppearance(String id, AppearanceFactory factory) {
        if (closed || !id.contains(":")) throw new IllegalArgumentException("Expected an active namespaced factory");
        return appearances.register(id, factory);
    }

    public CompletableFuture<java.util.Map<ActivePet, ActivePet.State>> sampleDiagnostics() {
        return PetMotion.sample(liveInstances(), engine.loops());
    }

    public String diagnostics() {
        return "revision=" + catalog().revision() + " pending=" + userStore.pendingWrites()
                + " permissions=" + (gameplay.permissions().isLuckPermsBacked() ? "LuckPerms" : "Bukkit")
                + " shardTicks=" + java.util.Arrays.toString(engine.loops().tickCounts());
    }
}

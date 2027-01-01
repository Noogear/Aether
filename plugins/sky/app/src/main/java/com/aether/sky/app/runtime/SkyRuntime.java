package com.aether.sky.app.runtime;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.ActionHintRegistry;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.aether.sky.api.SkyViews;
import com.aether.sky.app.blueprint.BlueprintCatalog;
import com.aether.sky.app.blueprint.BlueprintEditor;
import com.aether.sky.app.blueprint.BlueprintPlacement;
import com.aether.sky.app.config.IslandEffects.Cue;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.economy.SkyPayments;
import com.aether.sky.app.i18n.SkyFeedback;
import com.aether.sky.app.i18n.SkyLabels;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.protection.IslandProtection;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.app.snapshot.IslandSnapshots;
import com.aether.sky.app.storage.SkyAudit;
import com.aether.sky.app.team.CoopExpiry;
import com.aether.sky.app.team.IslandInvitations;
import com.aether.sky.app.world.ServerSpawn;
import com.aether.sky.app.world.WorldDirectory;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Composes the active Sky services and implements the public Sky API. */
public final class SkyRuntime implements SkyService {
    /** Command and view lifecycle bound to this runtime instance. */
    public interface UserInterface {
        SkyCommandRegistry commands();
        SkyViews views();
        void install(ResourceScope scope);
        void refresh(UUID island);
    }

    public final AetherPlugin plugin;
    private final UserInterface ui;
    private final ActionHintRegistry hints = new ActionHintRegistry();
    @Override public ActionHintRegistry hints() { return hints; }
    public final SkyFeedback feedback;
    volatile SkyConfig config;
    final MessageBundle messages;
    public final IslandPermissions flags;
    public final SkyPayments payments;
    public final IslandSnapshots snapshots;
    final com.aether.sky.app.storage.StorageTransactions storageTransactions = new com.aether.sky.app.storage.StorageTransactions(
            (island, operation) -> repository().storageDecision(island, operation));
    public final SafeTeleportService teleports;
    public final BlueprintCatalog blueprints;
    public final BlueprintPlacement placement;
    public final BlueprintEditor blueprintEditor;
    public final IslandLifecycle lifecycle;
    public final IslandPresence presence;
    public final IslandInvitations invitations;
    final CoopExpiry coopExpiry;
    public final IslandProtection gate;
    final PersistentChunkGuard chunks = new PersistentChunkGuard(this);
    public final WorldDirectory worldDirectory;
    final SkyBootstrap bootstrap;
    public final SkyLabels labels;
    public final IslandAuthorization access;
    private final AtomicReference<@Nullable Predicate<Block>> warpSign = new AtomicReference<>();
    private final AtomicReference<@Nullable GameModeProfile> active = new AtomicReference<>();
    volatile @Nullable SkyStorage storage;
    volatile boolean installed;
    private volatile boolean ready;
    volatile @Nullable Throwable startupError;
    volatile @Nullable IslandRepository repo;
    final IslandExpansion expansion;
    public final IslandTravel travel;
    public final ServerSpawn spawn;

    public SkyRuntime(AetherPlugin plugin, ComponentContext context, Function<SkyRuntime, UserInterface> presentation) {
        this.plugin = plugin;
        worldDirectory = new WorldDirectory();
        var policies = new PolicyReload(this);
        flags = new IslandPermissions(worldDirectory::keys, policies.loadPolicies());
        config = SkyConfig.createHandle(plugin, context, next -> config = next).get();
        messages = new MessageBundle("sky", plugin, context);
        payments = new SkyPayments(plugin, () -> config.economy());
        teleports = plugin.get(SafeTeleportService.class);
        snapshots = new IslandSnapshots(plugin, worldDirectory, () -> config);
        expansion = new IslandExpansion(this);
        travel = new IslandTravel(this);
        spawn = new ServerSpawn(worldDirectory, teleports, plugin.getSLF4JLogger());
        labels = new SkyLabels(messages, flags, worldDirectory);
        feedback = new SkyFeedback(this, labels, plugin.getSLF4JLogger());
        blueprints = new BlueprintCatalog(plugin, this, this::mode);
        placement = new BlueprintPlacement(plugin, worldDirectory, blueprints, snapshots);
        blueprintEditor = new BlueprintEditor(plugin, this, feedback, blueprints, placement);
        lifecycle = new IslandLifecycle(this);
        presence = new IslandPresence(this);
        invitations = new IslandInvitations(plugin.scheduler()::runAsyncDelayed, flags, presence::refreshVisitor);
        coopExpiry = new CoopExpiry(plugin, this, feedback, () -> repo, () -> config.limits().coop());
        bootstrap = new SkyBootstrap(this);
        access = new IslandAuthorization(this);
        gate = new IslandProtection(plugin, this, worldDirectory, flags, () -> repo, labels, presence::bypass, context.scope());
        context.registerReloadable(policies);
        ui = presentation.apply(this);
    }

    public void install(ResourceScope scope) {
        blueprintEditor.install(scope);
        ui.install(scope);
        bootstrap.install(scope);
    }

    void setReady(boolean value) {
        ready = value;
    }
    public @Nullable Throwable startupError() { return startupError; }
    public boolean storageReady() { return storage != null; }
    <T> CompletableFuture<T> withRepository(Function<IslandRepository, CompletableFuture<T>> fn) {
        IslandRepository r = repo;
        return !ready() || r == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : fn.apply(r);
    }

    public IslandRepository repository() { return Objects.requireNonNull(repo, "Island repository not initialized"); }
    public SkyConfig config() { return config; }
    public SkyStorage storage() { return Objects.requireNonNull(storage, "Storage not initialized"); }
    @Override public SkyAudit audit() { return storage().audit(); }
    public DatabasePool db() { return storage().tables().db; }
    private @Nullable SkyPlayers players() { return storage == null ? null : storage.players(); }

    @Override
    public Registration bind(GameModeProfile profile) {
        Objects.requireNonNull(profile);
        if (!active.compareAndSet(null, profile)) {
            plugin.getSLF4JLogger().warn(text(null, "profile-log", mode().id(), profile.id()));
            throw new IllegalStateException("Only one game mode may be active");
        }
        if (installed && storage != null) plugin.scheduler().runGlobalDelayed(1, bootstrap::tryStart);
        return () -> {
            if (active.compareAndSet(profile, null)) bootstrap.resetStarted();
        };
    }

    @Override public SkyService.Storage islandStorage() { return storageTransactions; }

    @Override public Registration onReady(Runnable action) { return bootstrap.onReady(action); }
    @Override public Registration onIslandEnter(Consumer<UUID> listener) { return presence.onIslandEnter(listener); }
    @Override public Set<UUID> occupiedIslands() { return ready ? repo.directory.occupiedIslands() : Set.of(); }

    @Override
    public Registration onReset(String id, Function<Island, @Nullable ResetChange> prepare) {
        return lifecycle.resets.register(id, prepare);
    }

    @Override public void refreshMapPois() { bootstrap.refreshMapPois(); }
    @Override
    public <T> ConfigHandle<T> registerConfig(
            AetherPlugin addon, ComponentContext context, String id, String file, YamlCodec<T> codec,
            @Nullable Consumer<ConfigHandle.Builder<T>> customize
    ) {
        var builder = ConfigHandle.ofCodec(id, addon.getDataPath().resolve(file), codec)
                .defaultResource(() -> addon.getResource(file))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING);
        if (customize != null) customize.accept(builder);
        var handle = builder.build();
        registerReloadable(context, handle);
        return handle;
    }

    @Override
    public Registration registerReloadable(ComponentContext context, Reloadable reloadable) {
        context.registerReloadable(reloadable);
        return context.scope().own(plugin.container().registerReloadable(reloadable));
    }

    GameModeProfile mode() { return Objects.requireNonNull(active.get(), () -> text(null, "no-profile-log")); }
    @Override public @Nullable GameModeProfile profile() { return active.get(); }
    @Override public boolean ready() { return ready; }
    @Override public SkyCommandRegistry commands() { return ui.commands(); }
    @Override public SkyViews views() { return ui.views(); }
    @Override public IslandModifierService modifiers() { return payments; }
    @Override public Collection<Island> islands() { return ready ? repo.directory.all() : List.of(); }
    @Override public Collection<World> worlds() { return worldDirectory.all(); }
    @Override public String primaryWorld() { return worldDirectory.primaryName(); }
    @Override public @Nullable Island island(UUID id) { return ready ? repo.directory.get(id) : null; }
    @Override public @Nullable Island member(UUID player) { return ready ? repo.directory.member(player) : null; }
    @Override
    public @Nullable Island currentIsland(UUID player) {
        UUID id = ready ? repo.directory.position(player) : null;
        return id == null ? null : island(id);
    }

    @Override
    public Set<UUID> collaborators(UUID island) {
        var entry = ready ? repo.directory.entry(island) : null;
        return entry == null || entry.frozen() ? Set.of() : entry.access().collaborators();
    }

    @Override
    public Registration registerPlaceholders(com.aether.engine.text.CompiledNamespace namespace) {
        if (namespace.namespace().indexOf('_') >= 0) throw new IllegalArgumentException("Sky namespace cannot contain '_'");
        return bootstrap.placeholders.register(namespace.namespace(), namespace);
    }

    @Override public CurrencyId currency() { return payments.currency(); }
    @Override
    public CompletableFuture<Long> availableFundsAsync(UUID actor, @Nullable Island island) {
        return payments.availableFundsAsync(actor, island);
    }
    @Override
    public Registration registerWarpSign(Predicate<Block> bound) {
        if (!warpSign.compareAndSet(null, bound)) throw new IllegalStateException("Duplicate warp sign binding");
        return () -> warpSign.compareAndSet(bound, null);
    }

    boolean boundSign(Block block) {
        var bound = warpSign.get();
        return bound != null && bound.test(block);
    }

    @Override
    public Registration registerMapPoiSource(String id, Supplier<List<MapPoi>> source) {
        return bootstrap.registerMapPoiSource(id, source);
    }

    @Override public String formatMoney(long minor) { return payments.format(minor); }
    @Override public String formatMoney(long minor, @Nullable CurrencyId cur) { return payments.format(minor, cur); }
    @Override public String formatPlainMoney(long minor) { return payments.formatPlain(minor); }
    @Override public long parseMoney(String input) { return payments.parse(input); }
    private <T> CompletableFuture<T> withPlayers(Function<SkyPlayers, CompletableFuture<T>> fn) {
        SkyPlayers p = players();
        return p == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : fn.apply(p);
    }

    @Override public CompletableFuture<UUID> resolvePlayerId(String input) { return withPlayers(p -> p.resolveId(input)); }
    @Override public CompletableFuture<@Nullable UUID> findPlayerByName(String name) { return withPlayers(p -> p.byName(name)); }
    @Override public @Nullable String playerName(UUID player) { return storage == null ? null : storage.players().cachedName(player); }

    @Override public CompletableFuture<@Nullable String> resolvePlayerName(UUID player) { return withPlayers(p -> p.resolveName(player)); }
    @Override public CompletableFuture<Integer> playerStat(UUID player, String key) { return withPlayers(p -> p.stat(player, key)); }
    @Override public CompletableFuture<Integer> incrementPlayerStat(UUID player, String key, int delta) { return withPlayers(p -> p.incrementStat(player, key, delta)); }
    @Override public CompletableFuture<Void> clearPlayerStat(UUID player, String key) { return withPlayers(p -> p.clearStat(player, key)); }

    @Override public Island require(Player player, String permission) { return access.require(player, permission).view(); }

    public CompletableFuture<Island> resize(UUID islandId, int newSizeChunks, @Nullable UUID actor) {
        return expansion.resize(islandId, newSizeChunks, actor);
    }

    @Override
    public CompletableFuture<Island> expand(Island expected, UUID actor, int size, long price, SqlSession.SqlVoidWork tier, Runnable committed) {
        return access.withAccess(expected, null, null, actor, "upgrade", old -> expansion.expand(old, actor, size, price, tier, committed));
    }

    @Override
    public CompletableFuture<Island> expandSystem(Island expected, @Nullable UUID actor, int size,
                                                   SqlSession.SqlVoidWork tier, Runnable committed) {
        return access.withRevision(expected, old -> expansion.expandSystem(old, actor, size, tier, committed));
    }

    @Override
    public CompletableFuture<Void> purchase(UUID actor, Island island, long amount, String reason, SqlSession.SqlVoidWork update) {
        return payments.purchase(actor, island, amount, null, reason, delivered -> db().writeVoidAsync(session -> {
            update.execute(session);
            delivered.execute(session);
        }));
    }

    @Override
    public void previewExpansion(Player viewer, Island island, int nextSizeChunks) {
        expansion.previewExpansion(viewer, island, nextSizeChunks);
    }

    @Override
    public void notifyPlayer(UUID player, String key, Object... args) {
        SkyPlayers p = players();
        if (p != null) p.notify(player, message(key, args));
    }

    @Override
    public Component message(String key, Object... args) {
        return messages.render(key, args);
    }

    @Override
    public String text(@Nullable Player viewer, String key, Object... args) {
        return messages.text(viewer, key, args);
    }

    boolean managed(UUID id) { return worldDirectory.managed(id); }

    @Override
    public GameModeProfile.@Nullable Dimension dimension(World world) {
        return worldDirectory.dimension(world);
    }

    @Override
    public @Nullable Island at(UUID world, int x, int z) {
        return ready && managed(world) ? repo.directory.at(x, z) : null;
    }

    public @Nullable Island at(Location pos) {
        return pos.getWorld() == null ? null : at(pos.getWorld().getUID(), pos.getBlockX(), pos.getBlockZ());
    }

    @Override public long lastActiveAt(UUID island) { return ready ? repo.directory.lastActiveAt(island) : 0L; }

    @Override
    public Set<UUID> members(UUID id) {
        return ready ? repo.directory.members(id) : Set.of();
    }

    @Override
    public boolean trusted(UUID id, UUID player) {
        var entry = ready ? repo.directory.entry(id) : null;
        return entry != null && !entry.frozen() && !entry.access().visitor(player);
    }

    @Override
    public Set<UUID> requireMembers(Island expected) {
        if (!ready) throw new SkyProblem("loading");
        return repository().directory.requireMembers(expected);
    }

    @Override
    public @Nullable TemplateRank authorizedRank(UUID id, UUID player, String permission, boolean includeCoop) {
        return access.authorizedRank(id, player, permission, includeCoop);
    }

    @Override
    public com.aether.sky.api.ProtectionRuleRegistry protectionRules() { return flags.rules(); }

    @Override public boolean locked(UUID id, World world) { return access.locked(id, worldDirectory.find(world)); }
    @Override public boolean locked(UUID id, String worldKey) { return access.locked(id, worldDirectory.find(worldKey)); }
    @Override
    public boolean allowedBoth(UUID id, World world, UUID actor, String first, String second) {
        var dim = worldDirectory.find(world);
        var entry = ready && dim != null ? repo.directory.entry(id) : null;
        return entry != null && !entry.frozen() && entry.access().allowedBoth(actor, dim.index(), first, second);
    }

    @Override public boolean bypass(Player player) { return presence.bypass(player); }
    @Override public boolean allowed(UUID id, UUID player, String permission) { return access.allowed(id, player, permission); }
    @Override public boolean allowed(UUID id, World world, UUID player, String permission) { return access.allowed(id, worldDirectory.find(world), player, permission); }
    @Override public boolean allowed(UUID id, String worldKey, UUID player, String permission) { return access.allowed(id, worldDirectory.find(worldKey), player, permission); }

    @Override
    public void islandPermission(String key, String parent, boolean membersOnly, boolean memberDefault) {
        flags.registerIsland(key, parent, membersOnly, memberDefault);
    }

    @Override
    public void worldPermission(String key, String parent) {
        flags.register(key, parent, FlagDomain.WORLD);
    }

    @Override
    public int cap(Island island, String key, int fallback) {
        return plugin.get(RegionQuotaService.class).resolveCap(island.region(), key, fallback, RegionQuotaService.CapMergeMode.MAX);
    }

    @Override public boolean banned(UUID island, UUID player) { return ready && repo.directory.banned(island, player); }

    public boolean enter(IslandData data, String worldKey, UUID player) {
        return flags.mayEnter(data, worldKey, player) || (!data.bans().contains(player) && invitations.invited(data, player));
    }

    @Override
    public CompletableFuture<Boolean> visit(Player player, Island island, Location target, BooleanSupplier eligible) {
        return withRepository(r -> r.load(island.id()).thenCompose(data ->
                travel.teleport(player, data, target, true, bypass -> eligible.getAsBoolean())));
    }

    @Override
    public <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task) {
        return access.withAccess(expected, null, null, actor, permission, ignored -> task.get());
    }

    @Override
    public <T> CompletableFuture<T> exclusive(
            Island expected, String worldKey, UUID actor, String permission, Supplier<CompletableFuture<T>> task
    ) {
        return access.withAccess(expected, worldDirectory.requireCanonicalKey(worldKey), null, actor, permission, ignored -> task.get());
    }

    @Override
    public <T> CompletableFuture<T> exclusiveMove(Island expected, String source, String destination, UUID actor, String permission,
                                         Supplier<CompletableFuture<T>> task) {
        return access.withAccess(expected, worldDirectory.requireCanonicalKey(destination), worldDirectory.requireCanonicalKey(source),
                actor, permission, ignored -> task.get());
    }

    @Override
    public <T> CompletableFuture<T> exclusiveSystem(Island expected, Supplier<CompletableFuture<T>> task) {
        return withRepository(r -> r.withIslandLock(expected.id(), () -> {
            r.directory.requireActive(expected);
            return task.get();
        }));
    }

    @Override
    public <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID islandId, long amount, String reason,
                                          Supplier<CompletableFuture<T>> work) {
        return spend(payer, islandId, amount, null, reason, ignored -> work.get(), session -> {});
    }

    @Override
    public <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID islandId, long amount,
                                          @Nullable CurrencyId cur, String reason,
                                          Function<UUID, CompletableFuture<T>> work, SqlSession.SqlVoidWork arrived) {
        return payments.spend(payer, islandId == null ? null : island(islandId), amount, cur, reason, work, arrived);
    }

    @Override
    public void changed(@Nullable Island before, Island island, SkyEvents.Changed.Kind kind, @Nullable UUID actor) {
        if (kind == SkyEvents.Changed.Kind.CREATE) config.effects().play(plugin, island.owner(), Cue.CREATE);
        if (kind == SkyEvents.Changed.Kind.RESET) config.effects().play(plugin, island.owner(), Cue.RESET);
        if (kind == SkyEvents.Changed.Kind.RESIZE) config.effects().play(plugin, actor == null ? island.owner() : actor, Cue.RESIZE);
        if (kind == SkyEvents.Changed.Kind.DELETE || kind == SkyEvents.Changed.Kind.PURGE) {
            invitations.clearInvitationsForIsland(island.id());
        }
        if (kind == SkyEvents.Changed.Kind.TEAM || kind == SkyEvents.Changed.Kind.TRANSFER) {
            coopExpiry.reconcile(island.id());
        }
        if (SkyEvents.Changed.getHandlerList().getRegisteredListeners().length == 0) {
            publishChange(before, island, kind);
            return;
        }
        plugin.scheduler().runGlobal(() -> {
            new SkyEvents.Changed(before, island, kind, actor).callEvent();
            publishChange(before, island, kind);
        });
    }

    private void publishChange(@Nullable Island before, Island island, SkyEvents.Changed.Kind kind) {
        UUID id = island.id();
        ui.refresh(id);
        switch (kind) {
            case RENAME, BIOME, PORTAL -> { }
            case CREATE, RESET, DELETE, PURGE, RESTORE, RESIZE -> presence.refreshArea(before, island);
            default -> presence.refresh(id);
        }
    }

    public @Nullable Void log(Throwable ex) {
        plugin.getSLF4JLogger().error("Sky operation failed", ex);
        return null;
    }
}

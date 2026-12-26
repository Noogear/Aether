package com.aether.sky.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.aether.sky.api.SkyViews;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.economy.SkyPayments;
import com.aether.sky.app.i18n.SkyMessages;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.storage.SkyArchive;
import com.aether.sky.app.storage.SkySchema;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

final class SkyRuntime implements SkyService {
    private static final Set<String> BUILTIN_ROLES = Set.of("owner", "manager", "member", "visitor", "coop", "rule");

    final AetherSkyPlugin plugin;
    private final ConfigHandle<SkyConfig> configHandle;
    volatile SkyConfig config;
    final SkyMessages messages;
    final IslandPermissions flags = new IslandPermissions();
    final SkyPayments payments;
    final IslandSnapshots snapshots;
    final SkyCommands commands;
    final SkyAdminCommands adminCommands;
    final SafeTeleportService teleports;
    final SkyBlueprints blueprints;
    final SkyLifecycle lifecycle;
    final SkyMenus menus;
    final SkyPresence presence;
    final SkyTeams team;
    final ProtectionGate gate;
    final ProtectionBridge bridge;
    final SkyWorlds skyWorlds;
    final SkyBootstrap bootstrap;
    private final AetherRegistry<Supplier<List<MapPoi>>> mapPoiSources = AetherRegistry.create("sky_map_pois");
    private final AtomicReference<@Nullable GameModeProfile> active = new AtomicReference<>();
    private final Set<Runnable> readyCallbacks = ConcurrentHashMap.newKeySet();
    record Storage(SkySchema tables, SkyArchive archive, SkyPlayers players, ChunkJournal journal) {}
    volatile @Nullable Storage storage;
    volatile boolean installed;
    private volatile boolean ready;
    volatile @Nullable IslandRepository repo;
    volatile @Nullable Location spawn;

    SkyRuntime(AetherSkyPlugin plugin, ComponentContext context) {
        this.plugin = plugin;
        configHandle = SkyConfig.createHandle(plugin, context, next -> config = next);
        config = configHandle.get();
        messages = new SkyMessages(plugin, context, () -> config.defaultLocale());
        payments = new SkyPayments(plugin, () -> config.currency());
        teleports = plugin.get(SafeTeleportService.class);
        snapshots = new IslandSnapshots(this);
        commands = new SkyCommands(this);
        adminCommands = new SkyAdminCommands(this);
        blueprints = new SkyBlueprints(this);
        lifecycle = new SkyLifecycle(this);
        menus = new SkyMenus(this);
        presence = new SkyPresence(this);
        team = new SkyTeams(this);
        gate = new ProtectionGate(this);
        bridge = new ProtectionBridge(this, gate);
        skyWorlds = new SkyWorlds(this);
        bootstrap = new SkyBootstrap(this);
    }

    void install(ResourceScope scope) {
        blueprints.install(scope);
        bootstrap.install(scope);
    }

    void setReady(boolean value) { ready = value; }
    Storage storage() { return Objects.requireNonNull(storage, "Storage not initialized"); }
    DatabasePool db() { return storage().tables.db; }
    private @Nullable SkyPlayers players() { return storage == null ? null : storage.players; }

    void fireReadyCallbacks() {
        for (Runnable callback : readyCallbacks) {
            if (readyCallbacks.remove(callback)) callback.run();
        }
    }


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

    @Override
    public Registration onReady(Runnable action) {
        Objects.requireNonNull(action);
        readyCallbacks.add(action);
        if (ready && readyCallbacks.remove(action)) plugin.scheduler().runGlobal(action);
        return () -> readyCallbacks.remove(action);
    }

    @Override
    public Registration onReset(String id, Function<Island, @Nullable ResetChange> prepare) {
        return lifecycle.resets.register(id, prepare);
    }

    @Override public void refreshMapPois() { bootstrap.refreshMapPois(); }
    @Override public Registration registerReloadable(Reloadable reloadable) {
        return plugin.container().registerReloadable(reloadable);
    }

    List<MapPoi> collectMapPois() {
        List<MapPoi> out = new ArrayList<>();
        for (Supplier<List<MapPoi>> src : mapPoiSources.values()) out.addAll(src.get());
        return out;
    }

    GameModeProfile mode() { return Objects.requireNonNull(active.get(), () -> text(null, "no-profile-log")); }
    @Override public @Nullable GameModeProfile profile() { return active.get(); }
    @Override public boolean ready() { return ready; }
    @Override public SkyCommandRegistry commands() { return commands; }
    @Override public SkyViews views() { return menus; }
    @Override public IslandModifierService modifiers() { return payments; }
    @Override public Collection<Island> islands() { return ready ? repo.directory.all() : List.of(); }
    @Override public Collection<World> worlds() { return skyWorlds.all(); }
    @Override public @Nullable Island island(UUID id) { return ready ? repo.directory.get(id) : null; }
    @Override public @Nullable Island member(UUID player) { return ready ? repo.directory.member(player) : null; }
    @Override public CurrencyId currency() { return payments.currency(); }
    @Override
    public Registration registerMapPoiSource(String id, Supplier<List<MapPoi>> source) {
        return mapPoiSources.register(id, source);
    }

    @Override public String formatMoney(long minor) { return payments.format(minor); }
    @Override public String formatMoney(long minor, @Nullable CurrencyId cur) { return payments.format(minor, cur); }
    @Override public String formatPlainMoney(long minor) { return payments.formatPlain(minor, null); }
    @Override public String formatPlainMoney(long minor, @Nullable CurrencyId cur) { return payments.formatPlain(minor, cur); }
    @Override public long parseMoney(String input) { return payments.parse(input); }
    @Override public long parseMoney(String input, @Nullable CurrencyId cur) { return payments.parse(input, cur); }
    @Override public CompletableFuture<@Nullable UUID> findPlayerByName(String name) {
        SkyPlayers p = players();
        return p == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : p.byName(name);
    }
    @Override public @Nullable String playerName(UUID player) { return storage == null ? null : storage.players.cachedName(player); }
    @Override public CompletableFuture<Integer> playerStat(UUID player, String key) {
        SkyPlayers p = players();
        return p == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : p.stat(player, key);
    }
    @Override public CompletableFuture<Integer> incrementPlayerStat(UUID player, String key, int delta) {
        SkyPlayers p = players();
        return p == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : p.incrementStat(player, key, delta);
    }
    @Override public CompletableFuture<Void> clearPlayerStat(UUID player, String key) {
        SkyPlayers p = players();
        return p == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : p.clearStat(player, key);
    }

    @Override
    public CompletableFuture<Island> requireAsync(Player player, String permission) {
        IslandRepository r = repo;
        if (!ready || r == null) return CompletableFuture.failedFuture(new SkyProblem("loading"));
        UUID id = player.getUniqueId();
        Island m = member(id);
        if (m == null) return CompletableFuture.failedFuture(new SkyProblem("errors.membership"));
        return r.load(m.id()).thenApply(data -> {
            if (!permission.isEmpty() && !flags.allowed(data, id, permission)) throw new SkyProblem("errors.denied", permission);
            return data.view();
        });
    }

    @Override
    public CompletableFuture<Island> resize(UUID islandId, int newSizeChunks, @Nullable UUID actor) {
        return skyWorlds.resize(islandId, newSizeChunks, actor);
    }

    @Override
    public CompletableFuture<Island> expand(Island expected, UUID actor, int size, long price, SqlSession.SqlVoidWork tier, Runnable committed) {
        return withAccess(expected, actor, "upgrade", old -> skyWorlds.expand(old, actor, size, price, tier, committed));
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
        skyWorlds.previewExpansion(viewer, island, nextSizeChunks);
    }

    @Override
    public void notifyPlayer(UUID player, String key, Object... args) {
        SkyPlayers p = players();
        if (p != null) {
            p.notify(player, locale -> messages.rich(locale, key, args), locale -> messages.text(locale, key, args));
        }
    }

    String roleName(Player p, String role) {
        return BUILTIN_ROLES.contains(role) ? text(p, "permissions." + role) : role;
    }

    @Override
    public Component message(@Nullable Player viewer, String key, Object... args) {
        return messages.rich(viewer == null ? config.defaultLocale() : language(viewer.getUniqueId()), key, args);
    }

    @Override
    public String text(@Nullable Player viewer, String key, Object... args) {
        return messages.text(viewer == null ? config.defaultLocale() : language(viewer.getUniqueId()), key, args);
    }

    @Override
    public String language(UUID player) {
        if (storage == null) return config.defaultLocale();
        var data = storage.players.store.getCached(player);
        return data == null ? config.defaultLocale() : data.prefs().language();
    }

    boolean belowVoid(UUID id, double y) { return skyWorlds.belowVoid(id, y); }
    boolean managed(UUID id) { return skyWorlds.managed(id); }
    World world(String name) { return skyWorlds.byName(name); }
    World world(World.Environment env) { return skyWorlds.byEnvironment(env); }

    @Override
    public GameModeProfile.@Nullable Dimension dimension(World world) {
        return skyWorlds.dimension(world);
    }

    @Override
    public @Nullable Island at(UUID world, int x, int z) {
        return ready && managed(world) ? repo.directory.at(x, z) : null;
    }

    @Nullable Island at(Location pos) {
        return pos.getWorld() == null ? null : at(pos.getWorld().getUID(), pos.getBlockX(), pos.getBlockZ());
    }

    @Override public CompletableFuture<Island> load(UUID id) {
        IslandRepository r = repo;
        return !ready || r == null ? CompletableFuture.failedFuture(new SkyProblem("loading")) : r.load(id).thenApply(IslandData::view);
    }

    @Override
    public Set<UUID> members(UUID id) {
        var data = ready ? repo.cached(id) : null;
        return data == null ? Set.of() : Set.copyOf(data.members.keySet());
    }

    @Override
    public CompletableFuture<Set<UUID>> membersAsync(UUID id) {
        IslandRepository r = repo;
        return !ready || r == null ? CompletableFuture.failedFuture(new SkyProblem("loading"))
                : r.load(id).thenApply(data -> Set.copyOf(data.members.keySet()));
    }

    @Override
    public String role(UUID id, UUID player) {
        var data = ready ? repo.cached(id) : null;
        return data == null ? "visitor" : data.role(player);
    }

    @Override
    public CompletableFuture<String> roleAsync(UUID id, UUID player) {
        IslandRepository r = repo;
        return !ready || r == null ? CompletableFuture.failedFuture(new SkyProblem("loading"))
                : r.load(id).thenApply(data -> data.role(player));
    }

    @Override
    public boolean allowed(UUID id, UUID player, String permission) {
        var data = ready ? repo.cached(id) : null;
        return data != null && !lifecycle.frozen.contains(id) && flags.allowed(data, player, permission);
    }

    @Override
    public CompletableFuture<Boolean> allowedAsync(UUID id, UUID player, String permission) {
        IslandRepository r = repo;
        return !ready || r == null ? CompletableFuture.failedFuture(new SkyProblem("loading"))
                : r.load(id).thenApply(data -> !lifecycle.frozen.contains(id) && flags.allowed(data, player, permission));
    }

    @Override
    public void memberPermission(String key, String parent, boolean grantedByDefault) {
        flags.registerMember(key, parent, grantedByDefault);
        persistFlags();
    }

    @Override
    public void permission(String key, String parent) {
        flags.register(key, parent);
        persistFlags();
    }

    private void persistFlags() {
        if (ready && storage != null) {
            db().writeVoidAsync(s -> flags.persist(storage().tables, s, config.autoMigratePermissionParents())).exceptionally(this::log);
        }
    }

    @Override
    public int cap(Island island, String key, int fallback) {
        return plugin.get(RegionQuotaService.class).resolveCap(island.region(), key, fallback, RegionQuotaService.CapMergeMode.MAX);
    }

    @Override public boolean banned(UUID island, UUID player) { return ready && repo.directory.banned(island, player); }

    boolean enter(IslandData data, UUID player) {
        return data.mayEnter(player) || (!data.bans.contains(player) && team.invited(data, player));
    }

    @Override
    public CompletableFuture<Boolean> visit(Player player, Island island, Location target, BooleanSupplier eligible) {
        IslandRepository r = repo;
        if (!ready || r == null) return CompletableFuture.failedFuture(new SkyProblem("loading"));
        return r.load(island.id()).thenCompose(data -> travel(player, data, target, true, eligible));
    }

    CompletableFuture<Boolean> travel(Player player, IslandData data, Location target, boolean warmup, BooleanSupplier eligible) {
        UUID actor = player.getUniqueId();
        if (!enter(data, actor)) throw new SkyProblem("errors.locked");
        var options = warmup ? new SafeTeleportService.Options(16, config.warmupTicks(), config.teleport().platform())
                : SafeTeleportService.Options.IMMEDIATE;
        return teleports.teleport(player, target, options, pos -> {
            var latest = repo.cached(data.id);
            if (latest == null || lifecycle.frozen.contains(data.id)) throw new SkyProblem("errors.stale");
            if (!enter(latest, actor)) throw new SkyProblem("errors.locked");
            return data.area.contains(pos.getBlockX(), pos.getBlockZ()) && managed(pos.getWorld().getUID()) && eligible.getAsBoolean();
        });
    }

    @Override
    public <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task) {
        return withAccess(expected, actor, permission, ignored -> task.get());
    }

    private <T> CompletableFuture<T> withAccess(Island expected, UUID actor, String permission,
                                                 Function<IslandData, CompletableFuture<T>> task) {
        IslandRepository r = repo;
        if (!ready || r == null) return CompletableFuture.failedFuture(new SkyProblem("loading"));
        UUID id = expected.id();
        return r.locked(id, () -> r.load(id).thenCompose(data -> {
            if (!expected.equals(data.view()) || !data.members.containsKey(actor)) throw new SkyProblem("errors.stale");
            if (!flags.allowed(data, actor, permission)) throw new SkyProblem("errors.denied", permission);
            return task.apply(data);
        }));
    }

    @Override
    public CompletableFuture<Void> dirty(UUID id, World world, long[] keys, boolean biomes) {
        ChunkJournal j = storage == null ? null : storage.journal;
        if (j == null) return CompletableFuture.failedFuture(new SkyProblem("loading"));
        Island island = island(id);
        if (island == null) throw new SkyProblem("errors.stale");
        if (!managed(world.getUID())) throw new SkyProblem("errors.world");
        for (long key : keys) {
            if (!island.area().contains(PackedPos.chunkX(key) << 4, PackedPos.chunkZ(key) << 4)) {
                throw new SkyProblem("errors.outside");
            }
        }
        return j.record(id, world, keys, biomes);
    }

    @Override
    public <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID islandId, long amount, String reason,
                                          Supplier<CompletableFuture<T>> work) {
        return spend(payer, islandId, amount, null, reason, ignored -> work.get());
    }

    @Override
    public <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID islandId, long amount,
                                          @Nullable CurrencyId cur, String reason,
                                          Function<UUID, CompletableFuture<T>> work) {
        return payments.spend(payer, islandId == null ? null : island(islandId), amount, cur, reason, work);
    }

    @Override
    public void changed(@Nullable Island before, Island island, SkyEvents.Changed.Kind kind, @Nullable UUID actor) {
        plugin.scheduler().runGlobal(() -> {
            new SkyEvents.Changed(before, island, kind, actor).callEvent();
            MenuRefreshBus bus = plugin.get(MenuRefreshBus.class);
            bus.publish(SkyMenus.islandTopic(island.id()));
            bus.publish(SkyMenus.HUB);
            presence.refresh(island.id());
        });
    }

    @Nullable Void log(Throwable ex) {
        plugin.getSLF4JLogger().error("Sky operation failed", ex);
        return null;
    }
}

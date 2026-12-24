package com.aether.sky.app;

import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.app.config.SkyConfig;
import com.aether.sky.app.economy.Modifiers;
import com.aether.sky.app.economy.SkyPayments;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.player.SkyPlayerData;
import com.aether.sky.api.SkyProblem;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.world.VoidWorldGenerator;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGeometryService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyReadyEvent;
import com.aether.sky.api.SkyService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

final class SkyRuntime implements SkyService {
    private final IslandGeometry geometry = new IslandGeometry(this);
    final AetherSkyPlugin plugin;
    final SkyConfig config;
    final com.aether.sky.app.i18n.SkyMessages messages;
    final SkySchema tables;
    final com.aether.sky.app.storage.SkyArchive archive;
    final IslandPermissions flags = new IslandPermissions();
    final SkyPlayers players;
    final SkyPayments payments;
    final ChunkJournal journal;
    final IslandSnapshots snapshots;
    final SkyCommands commands;
    final SafeTeleportService teleports;
    final SkyBlueprints blueprints;
    final SkyLifecycle lifecycle;
    final SkyMenus menus;
    final SkyPresence presence;
    final SkyTeams team;
    final ProtectionGate gate;
    private final com.aether.core.registry.TypeRegistry<com.aether.core.db.SqlSession.SqlVoidWork> loaders =
            new com.aether.core.registry.TypeRegistry<>();
    private final Modifiers modifiers = new Modifiers();
    private final AtomicReference<@Nullable GameModeProfile> active = new AtomicReference<>();
    private volatile Map<UUID, World> worlds = Map.of();
    private volatile boolean ready;
    IslandRepository repo;
    volatile Location spawn;

    SkyRuntime(AetherSkyPlugin plugin, com.aether.core.kernel.ComponentContext context) {
        ResourceScope scope = context.scope();
        messages = new com.aether.sky.app.i18n.SkyMessages(plugin, context);
        this.plugin = plugin;
        config = SkyConfig.load(plugin);
        var pool = scope.own(new DatabasePool(config.database(), plugin.io(BackgroundIoExecutor.IoDomain.DATABASE)));
        tables = new SkySchema(pool);
        tables.migrate();
        archive = new com.aether.sky.app.storage.SkyArchive(tables, plugin.getDataPath());
        players = new SkyPlayers(plugin, tables, scope, messages);
        payments = new SkyPayments(plugin);
        teleports = plugin.get(SafeTeleportService.class);
        journal = new ChunkJournal(this);
        scope.onClose(journal::shutdown);
        snapshots = new IslandSnapshots(this);
        commands = new SkyCommands(this);
        blueprints = new SkyBlueprints(this);
        lifecycle = new SkyLifecycle(this);
        menus = new SkyMenus(this);
        presence = new SkyPresence(this);
        team = new SkyTeams(this);
        gate = new ProtectionGate(this);
    }

    void install(ResourceScope scope) {
        commands.install();
        menus.install(scope);
        presence.install(scope);
        plugin.registerListener(gate);
        scope.own(com.aether.gameplay.integration.CraftEngineHook.protect(plugin, gate::custom));
        plugin.registerListener(new WorldRules(this));
        plugin.registerListener(blueprints);
        plugin.registerListener(team);
        scope.own(plugin.get(ProtectionService.class).registerProvider(gate));
        scope.own(plugin.get(CombatProtectionService.class).registerTeamProvider(gate));
        scope.own(plugin.get(RegionQuotaService.class).registerProvider(gate));
        scope.own(plugin.get(PlaceholderService.class).registerNamespace(CompiledNamespace.builder("aethersky")
                .exact("name", p -> p == null || member(p.getUniqueId()) == null ? "" : member(p.getUniqueId()).name())
                .exact("size", p -> p == null || member(p.getUniqueId()) == null ? "0" : String.valueOf(member(p.getUniqueId()).area().sizeChunks()))
                .exact("id", p -> p == null || member(p.getUniqueId()) == null ? "" : member(p.getUniqueId()).id().toString())
                .build(), true));
        plugin.scheduler().runGlobalDelayed(1, this::start);
        scope.onClose(() -> ready = false);
    }

    private void start() {
        if (profile() == null) {
            plugin.getSLF4JLogger().warn(text(null, "standby-log"));
            return;
        }
        try {
            spawn = Bukkit.getWorlds().getFirst().getSpawnLocation();
            repo = new IslandRepository(this, new IslandStore(tables, mode()), config.preload());
            bindWorlds();
            blueprints.load().thenCompose(v -> storage().writeVoidAsync(s -> {
                archive.restoreRequested(s);
                presence.readSpawn(s);
                repo.start(s, config.preload());
                for (var loader : loaders.values()) loader.execute(s);
            }))
                    .thenRun(archive::clearRequest).thenCompose(v -> lifecycle.recover()).thenRun(() -> plugin.scheduler().runGlobal(this::online))
                    .exceptionally(this::log);
        } catch (RuntimeException ex) {
            log(ex);
        }
    }

    private void bindWorlds() {
        Map<UUID, World> result = new HashMap<>();
        for (var spec : mode().dimensions()) {
            if (!spec.name().matches("[a-z0-9_-]{1,48}")) throw new IllegalArgumentException(spec.name());
            var key = new NamespacedKey(plugin, spec.name());
            World world = Bukkit.getWorld(key);
            if (world == null) {
                world = WorldCreator.ofKey(key).environment(spec.environment())
                        .generateStructures(false).generator(new VoidWorldGenerator(spec.biome())).createWorld();
            }
            if (world == null || !world.key().equals(key) || !VoidWorldGenerator.isEmptyGenerator(world)) {
                throw new IllegalStateException(text(null, "generator-log", spec.name()));
            }
            if (world.equals(spawn.getWorld())) throw new IllegalStateException(text(null, "spawn-log"));
            VoidWorldGenerator.applyDefaults(world);
            result.put(world.getUID(), world);
            worlds = Map.copyOf(result);
        }
        if (result.size() != mode().dimensions().size()) throw new IllegalStateException("Duplicate dimensions");
        world(World.Environment.NORMAL);
    }

    private void online() {
        presence.applySpawn();
        ready = true;
        presence.players().forEach(p -> plugin.scheduler().runOnEntity(p, () -> presence.arrived(p), null));
        plugin.scheduler().runAsyncRepeating(1000, 1000, team::expire);
        plugin.scheduler().runAsyncRepeating(1000, 15000, () -> journal.drain().exceptionally(this::log));
        plugin.scheduler().runAsyncRepeating(1000, 86_400_000, () -> storage().writeVoidAsync(s ->
                s.update("DELETE FROM " + tables.audit + " WHERE created_at<?",
                        p -> p.setLong(1, System.currentTimeMillis() - 90L * 86_400_000))).exceptionally(this::log));
        new SkyReadyEvent(this).callEvent();
        plugin.getSLF4JLogger().info("Sky ready: mode={}, worlds={}, islands={}", mode().id(), worlds.size(), islands().size());
    }

    @Override
    public Registration bind(GameModeProfile profile) {
        Objects.requireNonNull(profile);
        if (!active.compareAndSet(null, profile)) {
            plugin.getSLF4JLogger().warn(text(null, "profile-log", mode().id(), profile.id()));
            throw new IllegalStateException("Only one game mode may be active");
        }
        return () -> {
            if (active.compareAndSet(profile, null)) ready = false;
        };
    }

    GameModeProfile mode() { return Objects.requireNonNull(active.get(), () -> text(null, "no-profile-log")); }
    @Override public @Nullable GameModeProfile profile() { return active.get(); }
    @Override public boolean ready() { return ready; }
    @Override
    public Registration initialize(String name, com.aether.core.db.SqlSession.SqlVoidWork loader) {
        if (ready) throw new IllegalStateException("Sky already started");
        return loaders.register(name, loader);
    }

    @Override public boolean welcomeEnabled() { return config.welcome(); }
    @Override public String table(String name) { return tables.extension(name); }
    @Override public DatabasePool storage() { return tables.db; }
    @Override public SkyCommandRegistry commands() { return commands; }
    @Override public com.aether.sky.api.SkyViews views() { return menus; }
    @Override public IslandGeometryService geometry() { return geometry; }
    @Override public IslandModifierService modifiers() { return modifiers; }
    @Override public Collection<Island> islands() { return ready ? repo.directory.all() : List.of(); }
    @Override public Collection<World> worlds() { return worlds.values(); }
    @Override public @Nullable Island island(UUID id) { return ready ? repo.directory.get(id) : null; }
    @Override public @Nullable Island member(UUID player) { return ready ? repo.directory.member(player) : null; }
    @Override public void notifyPlayer(UUID player, String key, Object... args) {
        players.notify(player, locale -> messages.text(locale, key, args));
    }

    String roleName(Player p, String role) {
        return BUILTIN_ROLES.contains(role) ? text(p, "permissions." + role) : role;
    }

    private static final Set<String> BUILTIN_ROLES = Set.of("owner", "manager", "member", "visitor", "coop", "rule");

    @Override
    public String text(@Nullable Player viewer, String key, Object... args) {
        return messages.text(viewer == null ? "zh_cn" : language(viewer.getUniqueId()), key, args);
    }
    @Override public CompletableFuture<List<String>> snapshots(UUID island) { return snapshots.list(island); }

    @Override public int resets(UUID player) {
        var data = players.store.getCached(player);
        return data == null ? 0 : data.progress().resets();
    }

    @Override public CompletableFuture<Void> clearResets(UUID player) {
        return players.store.mutateAsync(player, "", data -> data.progress(new SkyPlayerData.Progress(
                data.progress().createUntil(), 0, 0, data.progress().uses()))).thenApply(data -> null);
    }

    @Override
    public String language(UUID player) {
        var data = players.store.getCached(player);
        return data == null ? "zh_cn" : data.prefs().language();
    }

    boolean belowVoid(UUID id, double y) { return y < worlds.get(id).getMinHeight() - 2; }
    boolean managed(UUID id) { return worlds.containsKey(id); }
    World world(String name) {
        for (World world : worlds.values()) if (world.getName().equals(name)) return world;
        throw new IllegalArgumentException(text(null, "world-log", name));
    }

    World world(World.Environment env) {
        for (World world : worlds.values()) if (dimension(world).environment() == env) return world;
        throw new IllegalStateException(text(null, "dimension-log", env));
    }

    @Override public GameModeProfile.Dimension dimension(World world) {
        for (var spec : mode().dimensions()) if (spec.name().equals(world.key().value())) return spec;
        throw new IllegalArgumentException(world.getName());
    }

    @Override
    public @Nullable Island at(UUID world, int x, int z) {
        return ready && managed(world) ? repo.directory.at(x, z) : null;
    }

    @Nullable Island at(Location pos) { return at(pos.getWorld().getUID(), pos.getBlockX(), pos.getBlockZ()); }

    @Override
    public CompletableFuture<Island> load(UUID id) { return repo.load(id).thenApply(IslandData::view); }

    @Override
    public Set<UUID> members(UUID id) {
        var data = ready ? repo.cached(id) : null;
        return data == null ? Set.of() : Set.copyOf(data.members.keySet());
    }

    @Override
    public String role(UUID id, UUID player) {
        var data = ready ? repo.cached(id) : null;
        return data == null ? "visitor" : data.role(player);
    }

    @Override
    public boolean allowed(UUID id, UUID player, String permission) {
        var data = ready ? repo.cached(id) : null;
        return data != null && !lifecycle.frozen.contains(id) && flags.allowed(data, player, permission);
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
        if (ready) storage().writeVoidAsync(s -> flags.persist(tables, s)).exceptionally(this::log);
    }

    @Override
    public int cap(Island island, String key, int fallback) {
        return plugin.get(RegionQuotaService.class).resolveCap(island.region(), key, fallback, RegionQuotaService.CapMergeMode.MAX);
    }

    @Override public boolean banned(UUID island, UUID player) {
        return ready && repo.directory.banned(island, player);
    }

    boolean enter(IslandData data, UUID player) {
        return data.mayEnter(player) || (!data.bans.contains(player) && team.invited(data, player));
    }

    @Override
    public CompletableFuture<Boolean> visit(Player player, Island island, Location target, java.util.function.BooleanSupplier eligible) {
        return repo.load(island.id()).thenCompose(data -> {
            if (!island.equals(data.view())) throw new SkyProblem("errors.stale");
            return travel(player, data, target, true, eligible);
        });
    }

    CompletableFuture<Boolean> travel(Player player, IslandData data, Location target, boolean warmup,
                                      java.util.function.BooleanSupplier eligible) {
        UUID actor = player.getUniqueId();
        if (!enter(data, actor)) throw new SkyProblem("errors.locked");
        var options = warmup ? new SafeTeleportService.Options(16, config.warmupTicks(), true) : SafeTeleportService.Options.IMMEDIATE;
        return teleports.teleport(player, target, options, pos -> {
            var latest = repo.cached(data.id);
            if (latest == null || latest.version != data.version || lifecycle.frozen.contains(data.id)) throw new SkyProblem("errors.stale");
            if (!enter(latest, actor)) throw new SkyProblem("errors.locked");
            return data.area.contains(pos.getBlockX(), pos.getBlockZ()) && managed(pos.getWorld().getUID()) && eligible.getAsBoolean();
        });
    }

    @Override
    public <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task) {
        UUID id = expected.id();
        return repo.locked(id, () -> repo.load(id).thenCompose(data -> {
            if (!expected.equals(data.view()) || !data.members.containsKey(actor)) throw new SkyProblem("errors.stale");
            if (!flags.allowed(data, actor, permission)) throw new SkyProblem("errors.denied", permission);
            return task.get();
        }));
    }

    @Override
    public CompletableFuture<Void> dirty(UUID id, World world, long[] keys, boolean biomes) {
        Island island = Objects.requireNonNull(island(id));
        if (!managed(world.getUID())) throw new SkyProblem("errors.world");
        for (long key : keys) {
            if (!island.area().contains(com.aether.core.spatial.PackedPos.chunkX(key) << 4,
                    com.aether.core.spatial.PackedPos.chunkZ(key) << 4)) throw new SkyProblem("errors.outside");
        }
        return journal.record(id, world, keys, biomes);
    }

    @Override
    public <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amount, String reason,
                                          Supplier<CompletableFuture<T>> work) {
        return payments.spend(payer, island, amount, reason, work);
    }

    @Override
    public void changed(Island island, SkyChangeEvent.Kind kind) {
        plugin.scheduler().runGlobal(() -> {
            new SkyChangeEvent(island, kind).callEvent();
            plugin.get(com.aether.engine.ui.menu.MenuRefreshBus.class).publish(SkyMenus.HUB);
            presence.refresh(island.id());
        });
    }

    @Nullable Void log(Throwable ex) {
        plugin.getSLF4JLogger().error("Sky operation failed", ex);
        return null;
    }
}

package com.aether.sky.app;

import com.aether.gameplay.map.WebMapService;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.api.Island;
import com.aether.sky.app.integration.SkyQuests;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.storage.SkyArchive;
import com.aether.sky.app.storage.SkySchema;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Wires async database initialization, shared DB handle publication, placeholders, and integrations. */
final class SkyBootstrap {
    static final String DB_DOMAIN = "aether-sky";
    private final SkyRuntime sky;
    final BackgroundIoExecutor archiveIo;
    private CompletableFuture<Void> startup = CompletableFuture.completedFuture(null);
    private volatile @Nullable ResourceScope activeTasks;
    private volatile @Nullable Throwable startupError;
    private SkyMaps maps;
    final AetherRegistry<SqlSession.SqlVoidWork> loaders = AetherRegistry.create("sky_db_loaders");

    SkyBootstrap(SkyRuntime sky) {
        this.sky = sky;
        archiveIo = sky.plugin.createIoBulkhead("sky-archive", 1);
    }

    void initPolicies(ComponentContext context) {
        new SkyPolicyBundle(sky, context);
    }

    void install(ResourceScope scope) {
        sky.commands.install();
        sky.menus.install(scope);
        sky.presence.install(scope);
        sky.plugin.registerListener(sky.gate);
        sky.plugin.registerListener(new WorldRules(sky));
        if (sky.config.crossIslandHoppers()) sky.plugin.registerListener(new HopperGuard(sky));
        sky.plugin.registerListener(sky.blueprints);
        sky.plugin.registerListener(sky.team.chat);
        scope.own(sky.plugin.get(ProtectionService.class).registerProvider(sky.bridge));
        scope.own(sky.plugin.get(CombatProtectionService.class).registerTeamProvider(sky.bridge));
        scope.own(sky.plugin.get(RegionQuotaService.class).registerProvider(sky.bridge));
        registerPlaceholders(scope);
        maps = scope.own(new SkyMaps(sky.plugin.scheduler()::runAsync, sky.plugin.get(WebMapService.class),
                sky, () -> sky.config.integrations(), sky::collectMapPois));
        sky.plugin.registerListener(maps);
        new SkyQuests(sky.plugin, sky, () -> sky.config.integrations()).install(scope);
        sky.plugin.container().workScope().onClose(() -> {
            sky.installed = false;
            resetStarted();
        });
        sky.installed = true;
        archiveIo.supply(() -> initStorage(scope))
                .thenRun(() -> sky.plugin.scheduler().runGlobalDelayed(1, this::tryStart))
                .exceptionally(this::recordStartupFailure);
    }

    private Void initStorage(ResourceScope scope) {
        var io = sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
        DatabasePool pool = scope.own(new DatabasePool(sky.config.database(), io));
        SkySchema schema = new SkySchema(pool);
        schema.migrate();
        var archive = new SkyArchive(schema, sky.plugin.getDataPath());
        var players = new SkyPlayers(sky.plugin, schema, scope);
        var cleaner = new IslandSlotCleaner(sky, schema);
        sky.payments.attachSchema(schema, scope);
        SharedDatabaseRegistry.Handle handle = new SharedDatabaseRegistry.Handle() {
            @Override public DatabasePool pool() { return schema.db; }

            @Override
            public Registration registerTable(String tableName, List<String> dependsOn, SqlSession.SqlVoidWork loader) {
                if (sky.ready()) throw new IllegalStateException("Sky already started");
                schema.extension(tableName, dependsOn);
                return loaders.register(tableName, loader);
            }

            @Override public String table(String logicalName) { return schema.table(logicalName); }
        };
        scope.own(sky.plugin.get(SharedDatabaseRegistry.class).publish(DB_DOMAIN, handle));
        sky.storage = new SkyRuntime.Storage(schema, archive, players, cleaner);
        return null;
    }

    private void registerPlaceholders(ResourceScope scope) {
        scope.own(sky.plugin.get(PlaceholderService.class).registerNamespace(CompiledNamespace.builder("aethersky")
                .exact("name", p -> {
                    Island m = p == null ? null : sky.member(p.getUniqueId());
                    return m == null ? "" : m.name();
                })
                .exact("size", p -> {
                    Island m = p == null ? null : sky.member(p.getUniqueId());
                    return m == null ? "0" : String.valueOf(m.area().sizeChunks());
                })
                .exact("id", p -> {
                    Island m = p == null ? null : sky.member(p.getUniqueId());
                    return m == null ? "" : m.region().regionId();
                })
                .build(), true));
    }

    void refreshMapPois() {
        if (maps != null) maps.refreshPois();
    }

    @Nullable Throwable startupError() {
        return startupError;
    }

    synchronized void resetStarted() {
        sky.setReady(false);
        sky.skyWorlds.clear();
        startupError = null;
        ResourceScope previous = activeTasks;
        activeTasks = null;
        if (previous != null) previous.close();
    }

    synchronized void tryStart() {
        if (!sky.installed || sky.storage == null || activeTasks != null) return;
        if (sky.profile() == null) {
            sky.plugin.getSLF4JLogger().warn(sky.text(null, "standby-log"));
            return;
        }
        startupError = null;
        ResourceScope tasks = new ResourceScope(sky::log);
        activeTasks = tasks;
        // A retiring profile must finish its database and world work before the next one starts.
        startup = startup.thenCompose(v -> sky.plugin.scheduler().supplyGlobal(() -> start(tasks)))
                .thenCompose(stage -> stage)
                .thenCompose(v -> sky.plugin.scheduler().<Void>supplyGlobal(() -> {
                    bringOnline(tasks);
                    return null;
                })).exceptionally(error -> failed(tasks, error));
    }

    private CompletableFuture<Void> start(ResourceScope tasks) {
        if (tasks.isClosed()) return CompletableFuture.completedFuture(null);
        sky.spawn = Bukkit.getWorlds().getFirst().getSpawnLocation();
        IslandRepository repo = new IslandRepository(sky, new IslandStore(sky.storage().tables(), sky.mode()), sky.config.storage());
        sky.repo = repo;
        sky.skyWorlds.bind();
        int retain = sky.config.storage().backupRetain();
        SkyArchive archive = sky.storage().archive();
        return sky.plugin.get(SharedDatabaseRegistry.class).initialized(DB_DOMAIN)
                .thenCompose(v -> sky.blueprints.load())
                .thenCompose(v -> archiveIo.run(() -> {
                    String token = sky.db().writeTransaction(s -> {
                        if (tasks.isClosed()) throw new java.util.concurrent.CancellationException();
                        String request = archive.restoreRequested(s);
                        sky.skyWorlds.readSpawn(s);
                        repo.start(s, sky.config.preload());
                        return request;
                    });
                    archive.completeRestore(token, retain);
                }))
                .thenCompose(v -> tasks.isClosed() ? CompletableFuture.completedFuture(null) : sky.lifecycle.recover())
                .thenCompose(v -> tasks.isClosed() ? CompletableFuture.completedFuture(null)
                        : sky.db().writeVoidAsync(s -> {
                            if (tasks.isClosed()) throw new java.util.concurrent.CancellationException();
                            for (var loader : loaders.values()) loader.execute(s);
                        }));
    }

    private synchronized @Nullable Void failed(ResourceScope tasks, Throwable error) {
        if (activeTasks != tasks) return null;
        activeTasks = null;
        sky.setReady(false);
        tasks.close();
        return recordStartupFailure(error);
    }

    private @Nullable Void recordStartupFailure(Throwable ex) {
        sky.repo = null;
        sky.skyWorlds.clear();
        startupError = ex;
        sky.plugin.getSLF4JLogger().error(
                "Sky startup failed; inspect database/archive/world configuration and resolve before rebinding", ex);
        return null;
    }

    void startActiveTasks(ResourceScope tasks) {
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 1000, sky.team::expire));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 15000, () -> sky.storage().cleaner().drain().exceptionally(sky::log)));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 86_400_000, this::cleanupAudit));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(2000, 60_000, sky.payments::retryPendingRefunds));
    }

    private void bringOnline(ResourceScope tasks) {
        if (tasks.isClosed()) return;
        sky.skyWorlds.applySpawn();
        startActiveTasks(tasks);
        synchronized (this) {
            if (activeTasks != tasks) return;
            sky.setReady(true);
        }
        maps.syncAll();
        sky.presence.players().forEach(sky.presence::join);
        if (com.aether.sky.api.SkyEvents.Ready.getHandlerList().getRegisteredListeners().length != 0) {
            new com.aether.sky.api.SkyEvents.Ready(sky).callEvent();
        }
        sky.fireReadyCallbacks();
        sky.plugin.getSLF4JLogger().info("Sky ready: mode={}, worlds={}, islands={}",
                sky.mode().id(), sky.skyWorlds.all().size(), sky.islands().size());
    }

    void cleanupAudit() {
        SkySchema tables = sky.storage().tables();
        long cutoff = System.currentTimeMillis() - sky.config.storage().auditRetentionDays() * 86_400_000L;
        tables.db.writeVoidAsync(s -> s.update("DELETE FROM " + tables.audit + " WHERE created_at<?",
                p -> p.setLong(1, cutoff))).exceptionally(sky::log);
    }
}

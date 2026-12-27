package com.aether.sky.app.runtime;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.gameplay.map.WebMapService;
import com.aether.gameplay.quest.IslandQuestBridge.Scope;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.app.integration.IslandMapMarkers;
import com.aether.sky.app.integration.SkyQuests;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.app.repository.IslandStore;
import com.aether.sky.app.storage.SkyArchive;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.app.world.IslandSlotCleaner;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Wires async database initialization, shared DB handle publication, placeholders, and integrations. */
final class SkyBootstrap {
    static final String DB_DOMAIN = "aether-sky";
    private final SkyRuntime sky;
    private final BackgroundIoExecutor archiveIo;
    private CompletableFuture<Void> startup = CompletableFuture.completedFuture(null);
    private volatile @Nullable ResourceScope activeTasks;
    private IslandMapMarkers maps;
    final AetherRegistry<SqlSession.SqlVoidWork> loaders = AetherRegistry.create("sky_db_loaders");

    SkyBootstrap(SkyRuntime sky) {
        this.sky = sky;
        archiveIo = sky.plugin.createIoBulkhead("sky-archive", 1);
    }

    void install(ResourceScope scope) {
        sky.presence.install(scope);
        sky.gate.install(scope, sky.config.crossIslandHoppers(), sky.snapshots::restoring, sky::boundSign,
                () -> sky.config.limits().defaultMembers());
        sky.plugin.registerListener(sky.blueprintEditor.wandListener());
        sky.coopExpiry.install(scope);
        registerPlaceholders(scope);
        maps = scope.own(new IslandMapMarkers(sky.plugin.scheduler()::runAsync, sky.plugin.get(WebMapService.class),
                sky, () -> sky.config.integrations(), sky::collectMapPois));
        sky.plugin.registerListener(maps.listener());
        new SkyQuests(sky.plugin, this::questScope, () -> sky.config.integrations()).install(scope);
        sky.plugin.container().workScope().onClose(() -> {
            sky.installed = false;
            resetStarted();
        });
        sky.installed = true;
        archiveIo.supply(() -> initStorage(scope))
                .thenRun(() -> sky.plugin.scheduler().runGlobalDelayed(1, this::tryStart))
                .exceptionally(this::recordStartupFailure);
    }

    private @Nullable Scope questScope(UUID player) {
        var island = sky.member(player);
        if (island == null) return null;
        var entry = sky.repo.directory.entry(island.id());
        if (entry == null || entry.frozen() || !entry.access().members().contains(player)) return null;
        var growth = AetherServiceHub.find(IslandGrowthService.class);
        long level = growth == null ? 0L : growth.rank(entry.id()).level();
        return new Scope(entry.id(), entry.island().owner(), entry.access().members(), level);
    }

    private Void initStorage(ResourceScope scope) {
        var io = sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
        DatabasePool pool = scope.own(new DatabasePool(sky.config.database(), io));
        SkySchema schema = new SkySchema(pool);
        schema.migrate();
        var archive = new SkyArchive(schema, sky.plugin.getDataPath(), archiveIo);
        var players = new SkyPlayers(sky.plugin, schema, scope);
        var cleaner = new IslandSlotCleaner(sky.plugin, sky, schema);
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

    synchronized void awaitPublication(CompletableFuture<Void> finished) {
        startup = startup.thenCompose(_ -> finished);
    }

    synchronized void resetStarted() {
        sky.setReady(false);
        sky.worldDirectory.clear();
        sky.startupError = null;
        ResourceScope previous = activeTasks;
        activeTasks = null;
        if (previous != null) previous.close();
        startup = startup.thenRun(this::release);
    }

    private void release() {
        sky.repo = null;
        sky.flags.release();
    }

    synchronized void tryStart() {
        if (!sky.installed || sky.storage == null || activeTasks != null) return;
        if (sky.profile() == null) {
            sky.plugin.getSLF4JLogger().warn(sky.text(null, "standby-log"));
            return;
        }
        sky.startupError = null;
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
        sky.spawn.reset();
        sky.worldDirectory.bind(sky.plugin, sky.mode(), sky.spawn.location().getWorld(), sky.messages);
        var tables = sky.storage().tables();
        var store = new IslandStore(tables, sky.mode());
        var storage = sky.config.storage();
        int retain = storage.backupRetain();
        SkyArchive archive = sky.storage().archive();
        return sky.plugin.get(SharedDatabaseRegistry.class).initialized(DB_DOMAIN)
                .thenCompose(v -> sky.blueprints.load())
                .thenCompose(v -> archiveIo.run(() -> {
                    String token = sky.db().writeTransaction(s -> {
                        if (tasks.isClosed()) throw new java.util.concurrent.CancellationException();
                        String request = archive.restoreRequested(s);
                        sky.spawn.read(s, tables);
                        store.init(s);
                        sky.flags.persist(tables, s);
                        var repo = new IslandRepository(sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE),
                                sky.plugin.getSLF4JLogger(), sky::changed, store, storage, sky.flags);
                        repo.start(s);
                        sky.repo = repo;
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
        release();
        sky.worldDirectory.clear();
        sky.startupError = ex;
        sky.plugin.getSLF4JLogger().error(
                "Sky startup failed; inspect database/archive/world configuration and resolve before rebinding", ex);
        return null;
    }

    void startActiveTasks(ResourceScope tasks) {
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 1000, sky.coopExpiry::expire));
        var store = sky.repo.store;
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 15000, () ->
                sky.storage().cleaner().drain(store, sky.config.storage().drainBatch()).exceptionally(sky::log)));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 86_400_000, this::cleanupAudit));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(2000, 60_000, sky.payments::retryPendingRefunds));
    }

    private void bringOnline(ResourceScope tasks) {
        if (tasks.isClosed()) return;
        sky.spawn.apply();
        sky.presence.watchWorlds(tasks);
        startActiveTasks(tasks);
        synchronized (this) {
            if (activeTasks != tasks) return;
            sky.setReady(true);
        }
        maps.syncAll();
        sky.presence.attachOnline();
        if (com.aether.sky.api.SkyEvents.Ready.getHandlerList().getRegisteredListeners().length != 0) {
            new com.aether.sky.api.SkyEvents.Ready(sky).callEvent();
        }
        sky.fireReadyCallbacks();
        sky.plugin.getSLF4JLogger().info("Sky ready: mode={}, worlds={}, islands={}",
                sky.mode().id(), sky.worldDirectory.all().size(), sky.islands().size());
    }

    void cleanupAudit() {
        SkySchema tables = sky.storage().tables();
        long cutoff = System.currentTimeMillis() - sky.config.storage().auditRetentionDays() * 86_400_000L;
        tables.db.writeVoidAsync(s -> s.update("DELETE FROM " + tables.audit + " WHERE created_at<?",
                p -> p.setLong(1, cutoff))).exceptionally(sky::log);
    }
}

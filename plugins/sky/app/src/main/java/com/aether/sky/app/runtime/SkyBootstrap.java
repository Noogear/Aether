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
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService.MapPoi;
import com.aether.sky.app.integration.IslandMapMarkers;
import com.aether.sky.app.integration.SkyQuests;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.app.repository.IslandStore;
import com.aether.sky.app.storage.SkyArchive;
import com.aether.sky.app.storage.SkyAudit;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.app.world.IslandSlotCleaner;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Wires async database initialization, shared DB handle publication, placeholders, and integrations. */
final class SkyBootstrap {
    private static final class ReadyEntry {
        final Runnable action;
        final AtomicLong deliveredGen = new AtomicLong(-1L);
        ReadyEntry(Runnable action) { this.action = action; }
    }

    private final Set<ReadyEntry> readyCallbacks = ConcurrentHashMap.newKeySet();
    private final AtomicLong readyGen = new AtomicLong();
    static final String DB_DOMAIN = "aether-sky";
    private final SkyRuntime sky;
    private final BackgroundIoExecutor archiveIo;
    private CompletableFuture<Void> startup = CompletableFuture.completedFuture(null);
    private volatile @Nullable ResourceScope activeTasks;
    private IslandMapMarkers maps;
    private final AetherRegistry<Supplier<List<MapPoi>>> mapPoiSources = AetherRegistry.create("sky_map_pois");
    final AetherRegistry<CompiledNamespace> placeholders = AetherRegistry.create("sky_placeholders");
    final AetherRegistry<SqlSession.SqlVoidWork> loaders = AetherRegistry.create("sky_db_loaders");

    SkyBootstrap(SkyRuntime sky) {
        this.sky = sky;
        archiveIo = sky.plugin.createIoBulkhead("sky-archive", 1);
    }

    private void fireReadyCallbacks() {
        long gen = readyGen.get();
        for (ReadyEntry callback : readyCallbacks) deliverReady(callback, gen);
    }

    Registration onReady(Runnable action) {
        Objects.requireNonNull(action);
        ReadyEntry callback = new ReadyEntry(action);
        readyCallbacks.add(callback);
        try {
            if (sky.ready()) {
                long gen = readyGen.get();
                sky.plugin.scheduler().runGlobal(() -> deliverReady(callback, gen));
            }
            return () -> readyCallbacks.remove(callback);
        } catch (RuntimeException | Error failure) {
            readyCallbacks.remove(callback);
            throw failure;
        }
    }

    private void deliverReady(ReadyEntry callback, long gen) {
        if (!sky.ready() || gen != readyGen.get() || !readyCallbacks.contains(callback)) return;
        if (callback.deliveredGen.getAndUpdate(prev -> Math.max(prev, gen)) >= gen) return;
        try {
            callback.action.run();
        } catch (RuntimeException failure) {
            sky.log(failure);
        }
    }

    void install(ResourceScope scope) {
        sky.presence.install(scope);
        sky.gate.install(scope, sky::config, sky.snapshots::restoring, sky::boundSign, sky.presence::tracing);
        sky.plugin.registerListener(sky.blueprintEditor.wandListener());
        sky.coopExpiry.install(scope);
        registerPlaceholders(scope);
        maps = scope.own(new IslandMapMarkers(sky.plugin.scheduler()::runAsync, sky.plugin.get(WebMapService.class),
                sky, () -> sky.config.integrations(), this::collectMapPois,
                () -> SkyPlayers.islandOwnerNames(sky.storage().tables(), sky.mode().id())));
        sky.plugin.get(com.aether.engine.session.SessionRegistry.class).addListener(maps, scope);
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
        var players = new SkyPlayers(sky.plugin, schema, scope, () -> sky.config.feedback().border());
        var cleaner = new IslandSlotCleaner(sky.plugin, sky, schema, area ->
                sky.chunks.requireFree(area).thenCompose(v -> sky.presence.evictInArea(area)));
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
        var audit = scope.own(new SkyAudit(schema, io, sky::log));
        sky.storage = new SkyStorage(schema, archive, players, cleaner, audit,
                scope.own(new IslandRetention(sky, schema, io)));
        return null;
    }

    private void registerPlaceholders(ResourceScope scope) {
        var namespace = new IslandPlaceholders(sky, sky.plugin.get(com.aether.engine.session.SessionRegistry.class))
                .compile(placeholders);
        scope.own(sky.plugin.get(PlaceholderService.class).registerNamespace(namespace));
    }

    void refreshViews() {
        sky.presence.refreshAll();
        maps.syncAll();
    }

    Registration registerMapPoiSource(String id, Supplier<List<MapPoi>> source) {
        var registration = mapPoiSources.register(id, source);
        try {
            refreshMapPois();
            return () -> {
                registration.close();
                refreshMapPois();
            };
        } catch (RuntimeException | Error failure) {
            registration.close();
            throw failure;
        }
    }

    private List<MapPoi> collectMapPois() {
        List<MapPoi> out = new ArrayList<>();
        for (Supplier<List<MapPoi>> src : mapPoiSources.values()) {
            try {
                out.addAll(src.get());
            } catch (RuntimeException failure) {
                sky.log(failure);
            }
        }
        return out;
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

    private void bindWorlds() {
        sky.spawn.reset();
        var grid = sky.mode().grid();
        if (grid.spacing() == grid.maximum() && !sky.config.worlds().overrideSpacing()) throw new SkyProblem("errors.spacing");
        sky.worldDirectory.bind(sky.plugin, sky.mode(), sky.spawn.location().getWorld(), sky.messages);
        sky.worldDirectory.all().forEach(sky.config.worlds()::apply);
        var spawn = sky.config.worlds().spawn();
        if (spawn.enabled() && !spawn.world().equals("*") && !sky.worldDirectory.keys().contains(spawn.world())) {
            throw new IllegalArgumentException("Unknown spawn dimension " + spawn.world());
        }
    }

    private CompletableFuture<Void> start(ResourceScope tasks) {
        if (tasks.isClosed()) return CompletableFuture.completedFuture(null);
        bindWorlds();
        var spawn = sky.config.worlds().spawn();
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
                        sky.lifecycle.retirement.bind(s, tables);
                        var repo = new IslandRepository(sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE),
                                sky.plugin.getSLF4JLogger(), sky::changed, store, storage, sky.flags, sky.storageTransactions);
                        repo.start(s);
                        if (spawn.enabled() && repo.directory.all().stream().anyMatch(i -> spawn.overlaps(i.area()))) {
                            throw new IllegalArgumentException("Spawn region overlaps an existing island");
                        }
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
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 1000, () -> {
            sky.audit().flushIfPending();
            sky.coopExpiry.expire();
        }));
        var retention = sky.storage().retention();
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(60_000, 60_000, retention::sample));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(120_000, 3_600_000, retention::scheduled));
        var store = sky.repo.store;
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 15000, () ->
                sky.storage().cleaner().drain(store, sky.config.storage().drainBatch()).exceptionally(sky::log)));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 86_400_000, this::cleanupAudit));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(2000, 60_000, () -> {
            sky.lifecycle.retirement.resume();
            sky.payments.retryPendingRefunds();
        }));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(60_000, 60_000, this::autoBackup));
    }

    private void autoBackup() {
        if (!sky.ready()) return;
        var config = sky.config.storage();
        var archive = sky.storage().archive();
        if (!archive.due(config.autoBackupMinutes()) || archive.busy()) return;
        archive.captureAsync(config.backupRetain(), sky.storage()::flushAsync)
                .whenComplete((file, error) -> {
                    if (error != null) sky.log(error);
                    else sky.plugin.getSLF4JLogger().info("Saved scheduled Sky backup {}", file);
                });
    }

    private void bringOnline(ResourceScope tasks) {
        if (tasks.isClosed()) return;
        sky.spawn.apply();
        sky.presence.watchWorlds(tasks);
        startActiveTasks(tasks);
        synchronized (this) {
            if (activeTasks != tasks) return;
            maps.bindWorlds();
            tasks.onClose(maps::retire);
            readyGen.incrementAndGet();
            sky.setReady(true);
        }
        maps.syncAll();
        sky.presence.attachOnline();
        if (com.aether.sky.api.SkyEvents.Ready.getHandlerList().getRegisteredListeners().length != 0) {
            new com.aether.sky.api.SkyEvents.Ready(sky).callEvent();
        }
        fireReadyCallbacks();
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

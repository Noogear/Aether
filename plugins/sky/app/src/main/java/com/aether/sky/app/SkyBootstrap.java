package com.aether.sky.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.api.Island;
import com.aether.sky.app.integration.SkyMaps;
import com.aether.sky.app.integration.SkyQuests;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.storage.SkyArchive;
import com.aether.sky.app.storage.SkySchema;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Wires async database initialization, shared DB handle publication, placeholders, and integrations. */
final class SkyBootstrap {
    static final String DB_DOMAIN = "aether-sky";
    private final SkyRuntime sky;
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile @Nullable ResourceScope activeTasks;
    private volatile @Nullable Throwable startupError;
    private SkyMaps maps;
    final AetherRegistry<SqlSession.SqlVoidWork> loaders = AetherRegistry.create("sky_db_loaders");

    SkyBootstrap(SkyRuntime sky) {
        this.sky = sky;
    }

    void install(ResourceScope scope) {
        sky.commands.install();
        sky.menus.install(scope);
        sky.presence.install(scope);
        sky.plugin.registerListener(sky.gate);
        sky.plugin.registerListener(new WorldRules(sky));
        if (sky.config.crossIslandHoppers()) sky.plugin.registerListener(new WorldRules.HopperGuard(sky));
        sky.plugin.registerListener(sky.blueprints);
        sky.plugin.registerListener(sky.team);
        scope.own(sky.plugin.get(ProtectionService.class).registerProvider(sky.bridge));
        scope.own(sky.plugin.get(CombatProtectionService.class).registerTeamProvider(sky.bridge));
        scope.own(sky.plugin.get(RegionQuotaService.class).registerProvider(sky.bridge));
        registerPlaceholders(scope);
        maps = new SkyMaps(sky.plugin, sky, () -> sky.config.integrations(),
                (key, args) -> sky.messages.text(sky.config.integrations().mapLocale(), key, args),
                sky::collectMapPois);
        maps.install(scope);
        new SkyQuests(sky.plugin, sky, () -> sky.config.integrations()).install(scope);
        sky.installed = true;
        sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE).supply(() -> initStorage(scope))
                .thenRun(() -> sky.plugin.scheduler().runGlobalDelayed(1, this::tryStart))
                .exceptionally(sky::log);
        scope.onClose(() -> {
            sky.setReady(false);
            stopActiveTasks();
        });
    }

    private Void initStorage(ResourceScope scope) {
        var io = sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
        DatabasePool pool = scope.own(new DatabasePool(sky.config.database(), io));
        SkySchema schema = new SkySchema(pool);
        schema.migrate();
        sky.tables = schema;
        sky.archive = new SkyArchive(schema, sky.plugin.getDataPath());
        sky.players = new SkyPlayers(sky.plugin, schema, scope, () -> sky.config.defaultLocale());
        sky.payments.attachSchema(schema);
        sky.journal = new ChunkJournal(sky);
        scope.onClose(sky.journal::shutdown);
        SharedDatabaseRegistry.Handle handle = new SharedDatabaseRegistry.Handle() {
            @Override public DatabasePool pool() { return schema.db; }

            @Override
            public Registration registerTable(String tableName, List<String> dependsOn, SqlSession.SqlVoidWork loader) {
                if (sky.ready()) throw new IllegalStateException("Sky already started");
                schema.extension(tableName, dependsOn);
                return loaders.register(tableName, loader);
            }

            @Override public String table(String logicalName) { return schema.extension(logicalName); }
        };
        scope.own(sky.plugin.get(SharedDatabaseRegistry.class).publish(DB_DOMAIN, handle));
        sky.storageReady = true;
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

    void stopActiveTasks() {
        ResourceScope prev = activeTasks;
        activeTasks = null;
        if (prev != null) prev.close();
    }

    @Nullable Throwable startupError() {
        return startupError;
    }

    void resetStarted() {
        started.set(false);
        startupError = null;
        stopActiveTasks();
    }

    private void replaceActiveTasks(Consumer<ResourceScope> installer) {
        stopActiveTasks();
        ResourceScope tasks = new ResourceScope(sky::log);
        activeTasks = tasks;
        installer.accept(tasks);
    }

    void tryStart() {
        if (!sky.storageReady) return;
        if (sky.profile() == null) {
            sky.plugin.getSLF4JLogger().warn(sky.text(null, "standby-log"));
            return;
        }
        if (!started.compareAndSet(false, true)) return;
        startupError = null;
        try {
            sky.spawn = Bukkit.getWorlds().getFirst().getSpawnLocation();
            IslandRepository repo = new IslandRepository(sky, new IslandStore(sky.tables, sky.mode()), sky.config.storage());
            sky.repo = repo;
            sky.skyWorlds.bind();
            int retain = sky.config.storage().backupRetain();
            SkyArchive archive = sky.archive;
            sky.blueprints.load().thenCompose(v -> sky.db().writeVoidAsync(s -> {
                archive.restoreRequested(s, retain);
                sky.skyWorlds.readSpawn(s);
                repo.start(s, sky.config.preload());
                for (var loader : loaders.values()) loader.execute(s);
            })).thenRun(archive::clearRequest)
                    .thenCompose(v -> sky.lifecycle.recover())
                    .thenRun(() -> sky.plugin.scheduler().runGlobal(this::bringOnline))
                    .exceptionally(ex -> recordStartupFailure(ex));
        } catch (RuntimeException ex) {
            recordStartupFailure(ex);
        }
    }

    private @Nullable Void recordStartupFailure(Throwable ex) {
        sky.repo = null;
        startupError = ex;
        sky.plugin.getSLF4JLogger().error(
                "Sky startup failed; inspect database/archive/world configuration and resolve before rebinding", ex);
        return null;
    }

    void startActiveTasks(ResourceScope tasks) {
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 1000, sky.team::expire));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(5000, 5000, sky.journal::periodicFlush));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 15000, () -> sky.journal.drain().exceptionally(sky::log)));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(1000, 86_400_000, this::cleanupAudit));
        tasks.own(sky.plugin.scheduler().runAsyncRepeating(2000, 60_000, sky.payments::retryPendingRefunds));
    }

    void bringOnline() {
        sky.skyWorlds.applySpawn();
        sky.setReady(true);
        sky.presence.players().forEach(p -> sky.players.ensureJoined(p).thenRun(() ->
                sky.plugin.scheduler().runOnEntity(p, () -> sky.presence.arrived(p), null)).exceptionally(sky::log));
        replaceActiveTasks(this::startActiveTasks);
        new com.aether.sky.api.SkyEvents.Ready(sky).callEvent();
        sky.fireReadyCallbacks();
        sky.plugin.getSLF4JLogger().info("Sky ready: mode={}, worlds={}, islands={}",
                sky.mode().id(), sky.skyWorlds.all().size(), sky.islands().size());
    }

    void cleanupAudit() {
        SkySchema tables = sky.tables;
        if (tables == null) return;
        long cutoff = System.currentTimeMillis() - sky.config.storage().auditRetentionDays() * 86_400_000L;
        tables.db.writeVoidAsync(s -> s.update("DELETE FROM " + tables.audit + " WHERE created_at<?",
                p -> p.setLong(1, cutoff))).exceptionally(sky::log);
    }
}

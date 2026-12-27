package com.aether.economy.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.player.PlayerDataStore;
import com.aether.gameplay.player.PlayerVisibilityService;
import org.bukkit.entity.Player;

import java.nio.file.Path;
import java.util.List;

/**
 * Declarative entry point for {@code AetherEconomy}.
 * Assembles config, Adventure messages, SQLite WAL ledger, Vault bridge, and Brigadier commands
 * exclusively on top of {@code AetherLib} with zero NMS, zero Netty, and zero raw {@code java.sql.*}.
 */
public final class AetherEconomyPlugin extends AetherPlugin {

    @Override
    protected List<Class<?>> requiredServices() {
        return List.of(SessionRegistry.class, BackgroundIoExecutor.class, PlayerVisibilityService.class);
    }

    @Override
    protected List<Object> components() {
        return List.of(new EconomyRuntimeComponent());
    }

    private final class EconomyRuntimeComponent implements ComponentLifecycle {

        @Override
        public void onStart(ComponentContext ctx) {
            Path dataDir = getDataPath();
            ConfigHandle<EconomyConfig> config = ConfigHandle.ofCodec(
                            "economy-config", dataDir.resolve("config.yml"), EconomyConfig.codec(dataDir)
                    )
                    .defaultResource(() -> getResource("config.yml"))
                    .validateReload(EconomyConfig::validateReload)
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .build();
            ctx.registerReloadable(config);

            var messages = new MessageBundle("economy", AetherEconomyPlugin.this, ctx);

            DatabaseConfig dbConfig = config.get().database();
            BackgroundIoExecutor lane = createIoBulkhead("economy-db", Math.max(4, dbConfig.readPoolSize() + 2));
            MemoryBackedLedger ledger = startLedger(ctx, config, dbConfig, lane);
            publishService(EconomyLedgerService.class, ledger);
            publishService(EconomyReportService.class, ledger.reports());

            scheduler().runAsyncRepeating(1_000L, 1_000L, ledger::flushPendingAsync);
            registerCommands(config, ledger, messages, lane);
            attachSessionLifecycle(ctx.scope(), ledger, lane);
            ctx.scope().own(PlayerDataStore.registerLoginHooks(
                    AetherEconomyPlugin.this, (id, _) -> ledger.preload(id)));

            getSLF4JLogger().info("AetherEconomy {} enabled ({} currencies, primary={})",
                    getPluginMeta().getVersion(),
                    config.get().currencies().all().size(),
                    config.get().currencies().primaryVault().id().code());
        }

        private void attachSessionLifecycle(ResourceScope scope, MemoryBackedLedger ledger, BackgroundIoExecutor lane) {
            var sessions = get(SessionRegistry.class);
            sessions.addListener(new SessionListener() {
                @Override
                public void onJoin(AetherSession session, Player player) {
                    ledger.attach(session, player.getName(), lane);
                }

                @Override
                public void onQuit(AetherSession session) {
                    ledger.release(session);
                }
            }, scope);
        }

        private void registerCommands(
                ConfigHandle<EconomyConfig> config,
                MemoryBackedLedger activeLedger,
                MessageBundle messages, BackgroundIoExecutor lane
        ) {
            var visibility = get(PlayerVisibilityService.class);
            var cmdSupport = new EconomyCommandSupport(
                    AetherEconomyPlugin.this, activeLedger, activeLedger.reports(), messages, lane,
                    AetherBrigadier.suggestStrings(command -> visibility.visibleNames(command.getSource().getSender())));
            EconomyPlayerCommands playerCommands = new EconomyPlayerCommands(config, cmdSupport);
            EconomyAdminCommands adminCommands = new EconomyAdminCommands(cmdSupport);
            AetherBrigadier.register(AetherEconomyPlugin.this, commands -> {
                playerCommands.register(commands);
                adminCommands.register(commands);
            });
        }

        private MemoryBackedLedger startLedger(
                ComponentContext ctx, ConfigHandle<EconomyConfig> config,
                DatabaseConfig dbConfig, BackgroundIoExecutor lane
        ) {
            DatabasePool pool = ctx.scope().own(new DatabasePool(dbConfig, lane));
            EconomySchema.initialize(pool);
            return ctx.scope().own(new MemoryBackedLedger(
                    () -> config.get().currencies(), pool, lane,
                    ex -> getSLF4JLogger().error("Economy persistence error", ex)
            ));
        }
    }
}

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
import com.aether.engine.text.MessageCatalog;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Declarative entry point for {@code AetherEconomy}.
 * Assembles config, Adventure messages, SQLite WAL ledger, Vault bridge, and Brigadier commands
 * exclusively on top of {@code AetherLib} with zero NMS, zero Netty, and zero raw {@code java.sql.*}.
 */
public final class AetherEconomyPlugin extends AetherPlugin {

    @Override
    protected List<Class<?>> requiredServices() {
        return List.of(SessionRegistry.class, BackgroundIoExecutor.class);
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
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .build();
            ctx.registerReloadable(config);

            MessageCatalog messages = MessageCatalog.builder("economy-lang", dataDir.resolve("lang/zh_CN.yml"))
                    .defaultResource(() -> getResource("lang/zh_CN.yml"))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .build();
            messages.registerGlobalTranslations(
                    Key.key("aether", "economy"), "aether.economy", Locale.SIMPLIFIED_CHINESE, ctx.scope()
            );
            ctx.registerReloadable(messages);

            DatabaseConfig dbConfig = config.get().database();
            BackgroundIoExecutor lane = createIoBulkhead("economy-db", Math.max(4, dbConfig.readPoolSize() + 2));
            MemoryBackedLedger ledger = startLedger(ctx, config, dbConfig, lane);
            publishService(EconomyLedgerService.class, ledger);
            publishService(EconomyReportService.class, ledger);

            scheduler().runAsyncRepeating(1_000L, 1_000L, ledger::flushPendingAsync);
            registerCommands(config, ledger, messages);
            attachSessionLifecycle(ctx.scope(), ledger, lane);
            SessionBridge bridge = new SessionBridge(ledger);
            getServer().getPluginManager().registerEvents(bridge, AetherEconomyPlugin.this);
            ctx.scope().onClose(() -> HandlerList.unregisterAll(bridge));

            getSLF4JLogger().info("AetherEconomy {} enabled ({} currencies, primary={})",
                    getPluginMeta().getVersion(),
                    config.get().currencies().all().size(),
                    config.get().currencies().primaryVault().id().code());
        }

        private void attachSessionLifecycle(ResourceScope scope, MemoryBackedLedger ledger, BackgroundIoExecutor lane) {
            get(SessionRegistry.class).addListener(new SessionListener() {
                @Override
                public void onJoin(AetherSession session, Player player) {
                    if (!ledger.isOnlineLoaded(session.playerId())) {
                        ledger.attachIfAbsent(session.playerId(), player.getName(), lane);
                    }
                }

                @Override
                public void onQuit(AetherSession session) {
                    ledger.onPlayerQuit(session.playerId());
                }
            }, scope);
        }

        private void registerCommands(
                ConfigHandle<EconomyConfig> config,
                MemoryBackedLedger activeLedger,
                MessageCatalog messages
        ) {
            EconomyCommandSupport cmdSupport = new EconomyCommandSupport(
                    AetherEconomyPlugin.this, activeLedger, activeLedger, messages
            );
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
            pool.migrate(EconomyMigrations.ALL);
            return ctx.scope().own(new MemoryBackedLedger(
                    () -> config.get().currencies(), pool, lane,
                    ex -> getSLF4JLogger().error("Economy write-behind persistence error", ex)
            ));
        }
    }

    private record SessionBridge(MemoryBackedLedger ledger) implements Listener {
        @EventHandler(priority = EventPriority.MONITOR)
        public void onAsyncPreLogin(AsyncPlayerPreLoginEvent event) {
            if (event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
                ledger.onPlayerJoin(event.getUniqueId(), event.getName());
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onConnectionClose(PlayerConnectionCloseEvent event) {
            UUID id = event.getPlayerUniqueId();
            if (Bukkit.getPlayer(id) == null) {
                ledger.onPlayerQuit(id);
            }
        }
    }
}

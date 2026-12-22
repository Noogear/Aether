package com.aether.economy.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.text.MessageCatalog;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.VaultHook;
import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Thin V3 declarative entry point for {@code AetherEconomy}.
 * Assembles config, Adventure messages, SQLite WAL ledger, Vault bridge, and Brigadier commands
 * exclusively on top of {@code AetherLib} with zero NMS, zero Netty, and zero raw {@code java.sql.*}.
 */
public final class AetherEconomyPlugin extends AetherPlugin {

    @Override
    protected List<Object> components() {
        return List.of(new EconomyRuntimeComponent());
    }

    private final class EconomyRuntimeComponent implements ComponentLifecycle, Listener {

        private @Nullable MemoryBackedLedger ledger;
        private @Nullable BackgroundIoExecutor dbIo;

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

            this.ledger = startLedger(ctx, config);
            publishService(EconomyLedgerService.class, ledger);
            publishService(EconomyReportService.class, ledger);
            VaultHook.install(AetherEconomyPlugin.this, ledger, ctx.scope());

            scheduler().runAsyncRepeating(1_000L, 1_000L, ledger::flushPendingAsync);
            registerCommands(config, ledger, messages);

            getSLF4JLogger().info("AetherEconomy {} enabled ({} currencies, primary={})",
                    getPluginMeta().getVersion(),
                    config.get().currencies().all().size(),
                    config.get().currencies().primaryVault().id().code());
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

        private MemoryBackedLedger startLedger(ComponentContext ctx, ConfigHandle<EconomyConfig> config) {
            DatabaseConfig dbConfig = config.get().database();
            BackgroundIoExecutor lane = createIoBulkhead("economy-db", Math.max(4, dbConfig.readPoolSize() + 2));
            this.dbIo = lane;
            DatabasePool pool = ctx.scope().own(new DatabasePool(dbConfig, lane));
            pool.migrate(EconomyMigrations.ALL);
            return ctx.scope().own(new MemoryBackedLedger(
                    () -> config.get().currencies(), pool, lane,
                    ex -> getSLF4JLogger().error("Economy write-behind persistence error", ex)
            ));
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onAsyncPreLogin(AsyncPlayerPreLoginEvent event) {
            MemoryBackedLedger active = this.ledger;
            if (active != null && event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
                active.onPlayerJoin(event.getUniqueId(), event.getName());
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerJoin(PlayerJoinEvent event) {
            MemoryBackedLedger active = this.ledger;
            BackgroundIoExecutor lane = this.dbIo;
            if (active != null && lane != null && !active.isOnlineLoaded(event.getPlayer().getUniqueId())) {
                UUID id = event.getPlayer().getUniqueId();
                String name = event.getPlayer().getName();
                lane.execute(() -> active.onPlayerJoin(id, name));
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerQuit(PlayerQuitEvent event) {
            MemoryBackedLedger active = this.ledger;
            if (active != null) {
                active.onPlayerQuit(event.getPlayer().getUniqueId());
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onConnectionClose(PlayerConnectionCloseEvent event) {
            MemoryBackedLedger active = this.ledger;
            UUID id = event.getPlayerUniqueId();
            if (active != null && (Bukkit.getServer() == null || Bukkit.getPlayer(id) == null)) {
                active.onPlayerQuit(id);
            }
        }
    }
}

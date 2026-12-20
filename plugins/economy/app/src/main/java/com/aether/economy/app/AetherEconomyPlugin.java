package com.aether.economy.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.MessageCatalog;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.hook.VaultHook;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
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

        @Override
        public void onStart(ComponentContext ctx) {
            Path dataDir = getDataPath();
            ConfigHandle<EconomyConfig> config = ConfigHandle.of(
                    "economy-config", dataDir.resolve("config.yml"),
                    () -> getResource("config.yml"), EconomyConfig::fromYaml
            );
            ctx.register(ConfigHandle.class, config);

            MessageCatalog messages = MessageCatalog.of(
                    "economy-lang", dataDir.resolve("lang/zh_CN.yml"),
                    () -> getResource("lang/zh_CN.yml")
            );
            ctx.register(MessageCatalog.class, messages);

            this.ledger = startLedger(ctx, dataDir, config);
            publishToSharedHub(ctx, ledger);
            VaultHook.installIfPresent(AetherEconomyPlugin.this, ledger, ctx.scope());

            Bukkit.getPluginManager().registerEvents(this, AetherEconomyPlugin.this);
            ctx.scope().onClose(() -> HandlerList.unregisterAll(this));
            scheduler().runAsyncRepeating(1_000L, 1_000L, ledger::flushPending);
            new EconomyCommandHandler(AetherEconomyPlugin.this, ledger, ledger, messages).registerAll();

            getSLF4JLogger().info("AetherEconomy V3 enabled ({} currencies, primary={})",
                    config.get().currencies().all().size(), config.get().currencies().primaryVault().id().code());
        }

        private MemoryBackedLedger startLedger(ComponentContext ctx, Path dataDir, ConfigHandle<EconomyConfig> config) {
            BackgroundIoExecutor io = ctx.get(BackgroundIoExecutor.class);
            Path dbPath = dataDir.resolve(config.get().databaseFile());
            DatabasePool pool = ctx.scope().own(new DatabasePool(DatabaseConfig.sqlite(dbPath, "aether-economy"), io));
            pool.migrate(EconomyMigrations.ALL);
            return ctx.scope().own(new MemoryBackedLedger(
                    () -> config.get().currencies(), pool, io,
                    ex -> getSLF4JLogger().error("Economy write-behind persistence error", ex)
            ));
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerJoin(PlayerJoinEvent event) {
            MemoryBackedLedger active = this.ledger;
            if (active != null) {
                UUID id = event.getPlayer().getUniqueId();
                String name = event.getPlayer().getName();
                scheduler().runAsync(() -> active.onPlayerJoin(id, name));
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerQuit(PlayerQuitEvent event) {
            MemoryBackedLedger active = this.ledger;
            if (active != null) {
                active.onPlayerQuit(event.getPlayer().getUniqueId());
            }
        }
    }

    private static void publishToSharedHub(ComponentContext ctx, MemoryBackedLedger ledger) {
        ctx.register(EconomyLedgerService.class, ledger);
        ctx.register(EconomyReportService.class, ledger);
        AetherServiceHub hub = AetherServiceHub.shared();
        if (hub != null) {
            hub.rootContainer().registerScoped(EconomyLedgerService.class, ledger, ctx.scope());
            hub.rootContainer().registerScoped(EconomyReportService.class, ledger, ctx.scope());
        }
    }
}

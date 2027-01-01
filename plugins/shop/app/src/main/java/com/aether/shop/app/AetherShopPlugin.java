package com.aether.shop.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.shop.api.ShopExtensions;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** 官服市场入口。商店恢复与可选模块的数据库注册使用同一启动窗口。 */
public final class AetherShopPlugin extends AetherPlugin {
    private volatile @Nullable ShopSettlement active;
    private final StorageBridge storageBridge = new StorageBridge();
    sealed interface Progress permits Resolved, NotApplicable, NotReady {}
    record Resolved(int stage) implements Progress {}
    enum NotApplicable implements Progress { INSTANCE }
    record NotReady(String reason) implements Progress {}

    record Location(UUID world, @Nullable UUID island, Progress progress) {
        @Nullable Integer stage() {
            return progress instanceof Resolved found ? found.stage() : null;
        }
    }

    private volatile Function<Player, @Nullable Location> position = AetherShopPlugin::outside;

    private static Location outside(Player player) {
        return new Location(player.getWorld().getUID(), null, NotApplicable.INSTANCE);
    }

    @Override protected List<Class<?>> requiredServices() {
        return List.of(EconomyLedgerService.class, ItemRegistry.class, SessionRegistry.class, SharedDatabaseRegistry.class,
                PlaceholderService.class, ViewNavHub.class, com.aether.engine.protocol.ItemPacketOverlayService.class);
    }

    @Override protected List<Object> components() {
        return List.of((ComponentLifecycle) this::start);
    }

    private void start(ComponentContext context) {
        var scope = context.scope();
        var ledger = get(EconomyLedgerService.class);
        var recipes = new PaperRecipes(this);
        var codec = ShopCatalog.codec(ledger.currencies());
        var catalog = ConfigHandle.<ShopCatalog>builder("shop-products", getDataPath().resolve("products.yml"),
                (section, diagnostics) -> {
                    var base = codec.decode(section, diagnostics);
                    return base == null ? null : recipes.bind(base, diagnostics);
                }).defaultResource(() -> getResource("products.yml"))
                .onDiagnostics(d -> getSLF4JLogger().warn("Market diagnostics {}", d.formatReport()))
                .syncMode(YamlSync.SyncMode.CREATE_ONLY).build();
        context.registerReloadable(catalog);
        recipes.listen(catalog);
        var lane = createIoBulkhead("shop-db", 4);
        var stores = get(SharedDatabaseRegistry.class);
        var market = new ShopMarket(this, catalog, context, recipes);
        storageBridge.attachPolicy(() -> market.display.options().trading().adminCreative());
        publishService(ShopExtensions.class, market.desk);
        publishService(com.aether.shop.api.ShopBookmarks.class, market.views.search);
        publishService(com.aether.shop.api.ShopSounds.class, market.display);
        publishService(com.aether.shop.api.ShopStorage.class, storageBridge);
        AetherBrigadier.register(this, market.commands::register);
        scope.own(scheduler().runGlobalRepeating(20, 20, new ShopRewards(this)::poll));
        var sky = new CompletableFuture<Void>();
        SoftPluginBinder.bindScoped(this, "AetherSky", () -> SkyBinding.install(this, sky), scope);
        if (!SoftPluginBinder.isEnabled("AetherSky")) sky.complete(null);
        container().workScope().onClose(() -> active = null);
        lane.supply(() -> {
            var pool = scope.own(new DatabasePool(DatabaseConfig.sqlite(getDataPath().resolve("shop.db"), "shop"), lane));
            var db = new ShopDatabase(pool);
            var journal = new ShopJournal(pool, db.migrate(), new WorthIndex());
            storageBridge.attachDatabase(pool, journal.items());
            scope.own(stores.publish("shop", db));
            return new ShopSettlement(journal, ledger, lane,
                    new ResourceReservationManager(() -> market.display.options().trading().lockWaitMs()));
        }).thenAccept(shop -> scheduler().runGlobalDelayed(1, () -> open(shop, stores, sky, market)))
                .whenComplete((v, error) -> {
                    if (error != null) {
                        storageBridge.failDatabase(error);
                        storageBridge.failExchange(error);
                        getSLF4JLogger().error("Shop database initialization failed", error);
                    }
                });
    }

    private void open(ShopSettlement shop, SharedDatabaseRegistry stores, CompletableFuture<Void> sky, ShopMarket market) {
        var work = container().workScope();
        var escrow = new EscrowJournal(shop);
        var boxes = new ContainerJournal(shop.journal(), escrow, market::deliverPurchase);
        var regions = storageBridge.regions();
        var routing = regions != null && regions.standby() ? CompletableFuture.<Void>completedFuture(null)
                : sky.thenCompose(v -> bankReady(shop));
        stores.initialized("shop").handle((v, error) -> {
            if (error != null) getSLF4JLogger().error("Shop extension failed to initialize", error);
            return v;
        }).thenCompose(v -> routing).thenCompose(v -> shop.recover((id, error) ->
                getSLF4JLogger().error("Shop intent remains reserved for review {}", id, error)))
                .thenCompose(v -> escrow.recover())
                .thenCompose(problems -> {
                    if (!escrow.available(com.aether.shop.api.ShopEscrow.Account.CONTAINER)) {
                        storageBridge.failExchange(new IllegalStateException("Container escrow blocked"));
                        return CompletableFuture.completedFuture(problems);
                    }
                    return boxes.recover().handle((v, error) -> {
                        if (error != null) {
                            storageBridge.failExchange(error);
                            getSLF4JLogger().error("Container recovery failed", error);
                        }
                        return problems;
                    });
                })
                .thenAccept(problems -> {
                    if (work.isClosed()) return;
                    for (var problem : problems.issues()) getSLF4JLogger().error("Shop escrow discrepancy {}", problem);
                    container().register(EscrowJournal.class, escrow);
                    market.desk.ready(shop, escrow);
                    work.own(get(PlaceholderService.class).registerNamespace(shop.journal().index().namespace(
                            market.catalog, shop.ledger().currencies(), market.display::online)));
                    container().register(ContainerJournal.class, boxes);
                    active = shop;
                    storageBridge.attachExchange(boxes);
                    getSLF4JLogger().info("Shop recovery complete");
                }).whenComplete((v, error) -> {
                    if (error != null) {
                        storageBridge.failExchange(error);
                        getSLF4JLogger().error("Shop recovery failed, trading remains closed", error);
                    }
                });
    }

    private static CompletableFuture<Void> bankReady(ShopSettlement shop) {
        if (shop.ledger().routingPolicy() instanceof com.aether.gameplay.economy.LedgerRoutingPolicy.ExpenseSettlement bank) {
            return bank.recovered();
        }
        return CompletableFuture.completedFuture(null);
    }

    java.util.concurrent.CompletableFuture<Void> resumeContainer(java.util.@Nullable UUID id) {
        var service = storageBridge.coordinator();
        if (service == null || id == null) return java.util.concurrent.CompletableFuture.completedFuture(null);
        return service.resume(id);
    }

    boolean containersAvailable() {
        var service = storageBridge.coordinator();
        return service != null && service.available();
    }

    @Nullable ShopSettlement active() { return active; }

    @Nullable Location location(Player player) { return position.apply(player); }

    /** 仅启用 Sky 时加载其 API。按当前世界和精确位置取岛，禁止将成员岛误作来访岛。 */
    private static final class SkyBinding {
        static com.aether.core.kernel.ResourceScope.Registration install(AetherShopPlugin plugin, CompletableFuture<Void> ready) {
            var sky = plugin.get(com.aether.sky.api.SkyService.class);
            var storage = new SkyStorageAdapter(sky, plugin.storageBridge, null);
            plugin.position = player -> {
                if (storage.standby()) return outside(player);
                if (!sky.ready()) return null;
                var location = player.getLocation();
                var found = sky.at(player.getWorld().getUID(), location.getBlockX(), location.getBlockZ());
                if (found == null) return outside(player);
                var world = player.getWorld().getUID();
                return new Location(world, found.id(), storage.progress(player.getUniqueId(), found.id(), world));
            };
            plugin.storageBridge.attachRegions(storage);
            var binding = sky.islandStorage().bind(storage);
            var handle = sky.onReady(() -> ready.complete(null));
            return () -> {
                binding.close();
                plugin.storageBridge.attachRegions(null);
                handle.close();
                plugin.position = AetherShopPlugin::outside;
            };
        }
    }
}

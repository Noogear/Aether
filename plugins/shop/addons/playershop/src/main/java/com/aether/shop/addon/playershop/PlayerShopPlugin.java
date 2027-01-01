package com.aether.shop.addon.playershop;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.NativeContainers;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.permission.PermissionService;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopBookmarks;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopStorage;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import net.kyori.adventure.text.Component;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.InventoryView;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** 目标箱位在玩家所属线程选定，实体物品和方块库存由各自的调度器执行。 */
public final class PlayerShopPlugin extends AetherPlugin implements Listener {
    private volatile @Nullable BoxTrade active;
    private ConfigHandle<PlayerShopConfig> settings;
    private MessageBundle text;
    private ShopSounds sounds;
    private Liquidations storage;
    private BoxViews views;
    private record StockWindow(Box box, InventoryView view) {}
    private SessionKey<StockWindow> stockWindow;

    @Override protected List<Class<?>> requiredServices() {
        return List.of(ShopStorage.class, ShopBookmarks.class, ShopSounds.class, SharedDatabaseRegistry.class,
                ManagedBlockService.class, ProtectionService.class, RegionQuotaService.class, PermissionService.class,
                SceneEngine.class, EconomyLedgerService.class, SessionRegistry.class,
                ItemRegistry.class, PlaceholderService.class, ViewNavHub.class);
    }

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::start); }

    private void start(ComponentContext ctx) {
        var service = get(ShopStorage.class);
        sounds = get(ShopSounds.class);
        text = new MessageBundle("playershop", this, ctx);
        settings = ConfigHandle.ofCodec("playershop-config", getDataPath().resolve("config.yml"), PlayerShopConfig.CODEC)
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .defaultResource(() -> getResource("config.yml"))
                .afterCommit(this::onConfigReload).build();
        ctx.registerReloadable(settings);
        storage = new Liquidations(this, new BoxIndex(this, ctx.scope()));
        ctx.scope().own(service.bind(storage));
        stockWindow = get(SessionRegistry.class).keys().register("playershop:stock", null,
                window -> storage.gate.closed(window.box()), true, ctx.scope());
        registerListener(this);
        views = new BoxViews(this, storage.index, text, sounds, ctx);
        container().workScope().onClose(() -> active = null);
        ctx.scope().own(get(SharedDatabaseRegistry.class).attachAsync("shop", handle -> {
            var db = new BoxStore(handle.pool(), service);
            var installed = storage.install(db);
            installed.thenCompose(v -> service.ready()).thenCompose(access -> {
                var trade = new BoxTrade(this, db, storage.index, access);
                return storage.mount().thenCompose(v -> storage.recover(service)).thenApply(v -> trade);
            }).whenComplete((trade, failure) -> {
                if (failure != null) getSLF4JLogger().error("Container market recovery failed", failure);
                else if (!ctx.scope().isClosed()) active = trade;
            });
            return installed;
        }));
        AetherBrigadier.register(this, this::commands);
    }

    PlayerShopConfig config() { return settings.get(); }

    private void onConfigReload(PlayerShopConfig cfg) {
        if (storage != null) storage.index.applyDisplay(cfg.hologramBudget());
    }

    boolean online() { return active != null; }

    @EventHandler public void stockClosed(InventoryCloseEvent event) {
        var session = get(SessionRegistry.class).find(event.getPlayer().getUniqueId());
        var window = session == null ? null : session.get(stockWindow);
        if (window != null && window.view() == event.getView() && session.remove(stockWindow, window)) {
            storage.gate.closed(window.box());
        }
    }

    boolean blocked(Box box) { return storage.gate.blocked(box); }

    void inspect(Player player, Box box) {
        if (blocked(box)) {
            player.sendMessage(text.render("busy"));
            return;
        }
        if (online() && (owner(player, box) || mayTrade(player, box))) views.open(player, box);
        else denied(player);
    }

    private void commands(Commands dispatcher) {
        var root = Commands.literal("pshop").requires(s -> online() && s.getSender() instanceof Player player
                && player.hasPermission(ShopAccess.USE));
        root.then(Commands.literal("create").then(Commands.argument("currency", StringArgumentType.word())
                .then(Commands.argument("buy", LongArgumentType.longArg(0))
                        .then(Commands.argument("sell", LongArgumentType.longArg(0))
                                .executes(c -> create((Player) c.getSource().getSender(), StringArgumentType.getString(c, "currency"),
                                        LongArgumentType.getLong(c, "buy"), LongArgumentType.getLong(c, "sell")))))));
        root.executes(c -> operate((Player) c.getSource().getSender(), "view", 0));
        for (String command : List.of("remove", "stock", "pause", "resume", "reconcile")) {
            var branch = Commands.literal(command);
            if (command.equals("reconcile")) branch.requires(s -> s.getSender().hasPermission(ShopAccess.ADMIN));
            if (command.equals("remove")) branch.then(Commands.argument("id", ArgumentTypes.uuid())
                    .requires(s -> s.getSender().hasPermission(ShopAccess.ADMIN))
                    .executes(c -> retire((Player) c.getSource().getSender(), c.getArgument("id", UUID.class))));
            root.then(branch.executes(c -> operate((Player) c.getSource().getSender(), command, 0)));
        }
        root.then(Commands.literal("price").then(Commands.argument("buy", LongArgumentType.longArg(0))
                .then(Commands.argument("sell", LongArgumentType.longArg(0)).executes(c -> {
                    var player = (Player) c.getSource().getSender();
                    var box = target(player);
                    return box == null ? denied(player) : manage(player, box, "price", LongArgumentType.getLong(c, "buy"),
                            LongArgumentType.getLong(c, "sell"));
                }))));
        root.then(Commands.literal("confirm").then(Commands.argument("id", ArgumentTypes.uuid())
                .executes(c -> views.confirm((Player) c.getSource().getSender(), c.getArgument("id", UUID.class)))));
        dispatcher.register(root.then(trade("buy")).then(trade("sell")).build(), text.text(null, "cmd-store"));
    }

    private LiteralArgumentBuilder<CommandSourceStack> trade(String side) {
        return Commands.literal(side).then(Commands.argument("amount", IntegerArgumentType.integer(1, ShopStorage.Offer.MAX_QUANTITY))
                .executes(c -> operate((Player) c.getSource().getSender(), side, IntegerArgumentType.getInteger(c, "amount"))));
    }

    private boolean allowed(Player player) { return get(ShopStorage.class).canTrade(player); }

    private boolean usable(Player actor, Block target) {
        return allowed(actor) && scheduler().isOnBlockThread(target.getWorld(), target.getX(), target.getZ());
    }

    private int create(Player player, String coin, long buy, long sell) {
        var trade = Objects.requireNonNull(active);
        var target = player.getTargetBlockExact(5);
        if (target == null) return feedback(player, "no-target");
        var item = player.getInventory().getItemInMainHand();
        if (item.isEmpty()) return feedback(player, "empty-hand");
        if (!usable(player, target)) return denied(player);
        if (!Box.Terms.valid(buy, sell)) return feedback(player, "bad-prices");
        var currency = get(EconomyLedgerService.class).currencies().find(coin);
        if (currency == null || !currency.rules().payable()) return feedback(player, "bad-currency");
        Box.Address address;
        try {
            address = Box.address(target, NativeContainers.physical(target));
        } catch (IllegalArgumentException | IllegalStateException notContainer) {
            return feedback(player, "bad-container");
        }
        var terms = new Box.Terms(ShopItems.encodeSample(item), currency.id(), buy, sell, false);
        UUID owner = player.getUniqueId();
        var region = get(ShopStorage.class).region(owner, address.world(), address.x(), address.z());
        var box = new Box(UUID.randomUUID(), owner, region.island(), address, terms, 1);
        if (!region.trusted() || !protectedAccess(player, box, ProtectionAction.CREATE_SHOP)) return denied(player);
        return saveNewBox(player, trade, target, address, box);
    }

    private int saveNewBox(Player player, BoxTrade trade, Block target, Box.Address address, Box box) {
        var cfg = config();
        int playerCap = get(PermissionService.class).resolveNumericLimit(player, cfg.playerLimitPolicy());
        var quotaService = get(RegionQuotaService.class);
        var regionId = quotaService.resolveRegion(target.getWorld(), address.x(), address.y(), address.z());
        int regionCap = player.hasPermission(PlayerShopConfig.BYPASS_QUOTA) ? Integer.MAX_VALUE
                : quotaService.resolveCap(regionId, PlayerShopConfig.QUOTA_KEY, cfg.defaultRegionLimit(),
                RegionQuotaService.CapMergeMode.MAX);
        return reply(player, "create", storage.exclusive(box, () -> storage.index.create(box, trade.store(), playerCap, regionCap)));
    }

    private boolean protectedAccess(Player player, Box box, ProtectionAction action) {
        var world = player.getWorld();
        if (!world.getUID().equals(box.address().world())) return false;
        for (long pos : box.address().positions()) {
            int x = PackedPos.blockX(pos), z = PackedPos.blockZ(pos);
            if (!scheduler().isOnBlockThread(world, x, z)) return false;
            var block = world.getBlockAt(x, PackedPos.blockY(pos), z);
            var region = get(ShopStorage.class).region(box.owner(), world.getUID(), x, z);
            if (!region.trusted() || !Objects.equals(box.island(), region.island())
                    || !get(ProtectionService.class).canPerform(player, block.getLocation(), action).allowed()) return false;
        }
        return true;
    }

    boolean mayExpand(Player player, Box box, Block added) {
        if (!online() || storage.gate.blocked(box) || !usable(player, added) || !player.getUniqueId().equals(box.owner())
                || box.address().main() != box.address().other() || storage.index.at(added) != null
                || get(ManagedBlockService.class).isProtected(added.getWorld().getUID(), added.getX(), added.getY(), added.getZ())) {
            return false;
        }
        var next = box.expand(PackedPos.packBlock(added.getX(), added.getY(), added.getZ()));
        return protectedAccess(player, next, ProtectionAction.CREATE_SHOP);
    }

    CompletableFuture<Box> expand(Box box, long adjacent, CompletableFuture<Void> mounted) {
        return storage.expand(box, adjacent, mounted);
    }

    boolean mayTrade(Player player, Box box) {
        Block target = player.getTargetBlockExact(5);
        return allowed(player) && target != null && box.equals(storage.index.at(target))
                && protectedAccess(player, box, ProtectionAction.TRADE_SHOP);
    }

    Component prices(Box.Terms terms) {
        if (terms.paused()) return text.render("closed");
        var currency = get(EconomyLedgerService.class).currencies().require(terms.coin());
        var buy = terms.buy() == 0 ? text.render("off") : Component.text(currency.format(terms.buy()));
        var sell = terms.sell() == 0 ? text.render("off") : Component.text(currency.format(terms.sell()));
        return text.render("prices", buy, sell, terms.coin().code());
    }

    @Nullable Box target(Player player) {
        var target = player.getTargetBlockExact(5);
        return target == null ? null : storage.index.at(target);
    }

    private int operate(Player player, String side, int amount) {
        var box = target(player);
        if (box == null) return feedback(player, "no-target");
        if (side.equals("buy") || side.equals("sell")) return views.preview(player, box, side.equals("buy"), amount);
        if (side.equals("view")) {
            inspect(player, box);
            return 1;
        }
        return manage(player, box, side, box.terms().buy(), box.terms().sell());
    }

    int denied(Player player) { return feedback(player, "denied"); }

    int feedback(Player player, String key, Object... args) {
        var message = text.render(key, args);
        views.feedback(player, message);
        player.sendMessage(message);
        sounds.play(player, Cue.NOTICE);
        return 0;
    }

    boolean owner(Player player, Box box) {
        return box.owner().equals(player.getUniqueId()) && box.equals(target(player)) && allowed(player)
                && protectedAccess(player, box, ProtectionAction.OPEN_CONTAINER);
    }

    int manage(Player player, Box box, String action, long buy, long sell) {
        var trade = active;
        if (trade == null || !allowed(player) || !box.equals(target(player))) return denied(player);
        if (storage.gate.blocked(box)) return feedback(player, "busy");
        if (!manages(player, box, action)) return denied(player);
        if (action.equals("price") && !Box.Terms.valid(buy, sell)) return feedback(player, "bad-prices");
        if (action.equals("stock") && !box.terms().paused()) return feedback(player, "pause-first");
        return manageAuthorized(player, trade, box, action, buy, sell);
    }

    private boolean manages(Player player, Box box, String action) {
        if ((action.equals("remove") || action.equals("reconcile")) && player.hasPermission(ShopAccess.ADMIN)) return true;
        return !action.equals("reconcile") && owner(player, box) && storage.index.accessible(box);
    }

    private int manageAuthorized(Player player, BoxTrade trade, Box box, String action, long buy, long sell) {
        var world = player.getWorld();
        var actor = player.getUniqueId();
        for (long pos : box.address().positions()) {
            if (!scheduler().isOnBlockThread(world, PackedPos.blockX(pos), PackedPos.blockZ(pos))) return denied(player);
        }
        if (action.equals("reconcile")) {
            var target = Objects.requireNonNull(player.getTargetBlockExact(5));
            return reply(player, action, storage.exclusive(box, () -> storage.index.reconcile(box, target, actor, trade.store())));
        }
        if (action.equals("remove") && player.hasPermission(ShopAccess.ADMIN) && storage.index.isolated(box)) {
            return reply(player, "remove", storage.exclusive(box, () -> remove(box, trade.store(), actor)));
        }
        var task = storage.trade(box, () -> change(player, trade, box, action, buy, sell));
        if (action.equals("price") || action.equals("pause") || action.equals("resume")) views.updated(player, box, task);
        return reply(player, action, task);
    }

    private CompletableFuture<Boolean> change(Player player, BoxTrade trade, Box box, String action, long buy, long sell) {
        box.resolve(player.getWorld());
        if (action.equals("remove")) return remove(box, trade.store(), player.getUniqueId());
        if (action.equals("stock")) {
            var session = get(SessionRegistry.class).require(player.getUniqueId());
            if (!storage.index.manage(box, player, Objects.requireNonNull(player.getTargetBlockExact(5)))) {
                return CompletableFuture.completedFuture(false);
            }
            boolean editing = storage.gate.opened(box);
            if (editing) {
                var previous = session.getAndSet(stockWindow, new StockWindow(box, player.getOpenInventory()));
                if (previous != null) storage.gate.closed(previous.box());
            } else player.closeInventory();
            return CompletableFuture.completedFuture(editing);
        }
        boolean paused = switch (action) {
            case "pause" -> true;
            case "resume" -> false;
            case "price" -> box.terms().paused();
            default -> throw new IllegalArgumentException("Unknown edit");
        };
        var next = box.change(buy, sell, paused);
        return trade.store().update(box, next).thenApply(updated -> {
            storage.index.change(box, updated, true);
            return true;
        });
    }

    private int retire(Player player, UUID id) {
        var trade = active;
        var box = storage.index.find(id);
        if (trade == null || box == null || storage.gate.blocked(box)) return denied(player);
        var actor = player.getUniqueId();
        return reply(player, "remove", storage.exclusive(box, () -> remove(box, trade.store(), actor)));
    }

    private CompletableFuture<Boolean> remove(Box box, BoxStore store, UUID actor) {
        return store.remove(box, actor).thenCompose(v -> storage.index.remove(box.id())).thenApply(done -> true);
    }

    int confirm(Player player, Box box, boolean buying, int amount, int taxPpm) {
        var trade = active;
        if (trade == null || !storage.index.trading(box)) return feedback(player, "expired");
        if (!mayTrade(player, box) || player.getUniqueId().equals(box.owner())) return denied(player);
        var task = storage.trade(box, () -> trade.run(box, player, buying, amount, taxPpm));
        var nav = get(ViewNavHub.class);
        var id = player.getUniqueId();
        nav.discardTop(id, views.qualify("confirm"));
        nav.discardTop(id, views.qualify("amount"));
        nav.discardTop(id, views.qualify("result"));
        nav.openAfter(player, scheduler(), task, done -> {
            if (done && online()) views.result(player, box, buying, amount, taxPpm);
            else if (online() && box.equals(target(player))) inspect(player, box);
        });
        return reply(player, buying ? "buy" : "sell", task);
    }

    private int reply(Player player, String action, CompletableFuture<Boolean> task) {
        var reply = scheduler().replyTo(player);
        task.whenComplete((ok, error) -> {
            if (error != null) {
                var cause = error;
                while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                if (cause instanceof BoxStore.QuotaExceeded quota) {
                    reply.accept(text.render(quota.region ? "quota-region" : "quota-player", quota.current, quota.limit));
                } else {
                    getSLF4JLogger().warn("Container operation incomplete", error);
                    reply.accept(text.render("unconfirmed"));
                }
            } else if (Boolean.TRUE.equals(ok)) {
                // 购买由交付票据唯一回执，放入背包和转入收件箱对应不同提示。
                if (action.equals("buy")) return;
                reply.accept(text.render("done-" + action));
                sounds.play(player, Cue.SUCCESS);
                return;
            } else reply.accept(text.render(switch (action) {
                case "create" -> "occupied";
                case "buy", "sell" -> "trade-failed";
                default -> "denied";
            }));
            sounds.play(player, Cue.NOTICE);
        });
        return 1;
    }
}

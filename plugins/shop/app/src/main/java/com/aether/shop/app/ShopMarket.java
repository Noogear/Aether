package com.aether.shop.app;

import com.aether.shop.api.ShopItems;
import com.aether.gameplay.economy.CurrencyId;
import org.jspecify.annotations.Nullable;
import com.aether.core.config.ConfigHandle;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.kernel.ComponentContext;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.Materials;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.MessageBundle;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.PreTradeEvent;
import com.aether.shop.app.CompositePoolQuoter.Query;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.domain.RecipeGraphEngine.Plan;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 会话只接受最后一次询价。读库不占用实体线程，事件只在玩家所属线程派发一次。 */
final class ShopMarket {
    record Preview(Order order, Plan plan, AetherShopPlugin.Location location, long itemEpoch, long created,
                   Map<CurrencyId, Long> taxes) {}
    record Receipt(Component message, @Nullable Order purchase, boolean inbox) {}
    static final String USE = "aethershop.use";
    final AetherShopPlugin plugin;
    final ConfigHandle<ShopCatalog> catalog;
    final MessageBundle messages;
    final ItemRegistry items;
    final SessionRegistry sessions;
    private final SessionKey<Preview> preview;
    private final SessionKey<UUID> requesting;
    private final SessionKey<Boolean> collecting;
    final ShopCommands commands;
    final ShopViews views;
    final ExchangeDesk desk;
    final MarketDisplay display;

    ShopMarket(AetherShopPlugin plugin, ConfigHandle<ShopCatalog> catalog, ComponentContext ctx, PaperRecipes recipes) {
        this.plugin = plugin;
        this.catalog = catalog;
        messages = new MessageBundle("shop", plugin, ctx);
        items = plugin.get(ItemRegistry.class);
        sessions = plugin.get(SessionRegistry.class);
        var scope = ctx.scope();
        preview = sessions.keys().register("shop:preview", null, null, true, scope);
        requesting = sessions.keys().register("shop:request", null, null, true, scope);
        collecting = sessions.keys().register("shop:collect", null, null, true, scope);
        display = new MarketDisplay(this, recipes, ctx);
        desk = new ExchangeDesk(this, ctx);
        commands = new ShopCommands(plugin, this, new AdminShopEditor(this, recipes), recipes);
        views = new ShopViews(this, ctx);
    }

    Iterable<String> products() { return catalog.get().keys(); }

    void open(Player player) {
        if (plugin.active() == null) player.sendMessage(messages.render("loading"));
        else views.open(player, "hub", Map.of());
    }

    ItemStack build(ShopCatalog.Product product, Player player) {
        String id = product.item();
        var material = Materials.match(id);
        if (material != null) return ItemStack.of(material);
        var custom = items.build(id, player);
        if (custom == null || custom.isEmpty()) throw new IllegalArgumentException("Unavailable item " + id);
        return custom.clone();
    }

    boolean basket(Player player) {
        var shop = plugin.active();
        if (shop == null || !authorized(player, shop)) {
            player.sendMessage(messages.render("unavailable"));
            return false;
        }
        var location = plugin.location(player);
        if (location == null) {
            player.sendMessage(messages.render("loading"));
            return false;
        }
        return new SellBasketScreen(this, shop, player, location).open();
    }

    static boolean canTrade(GameMode mode) {
        return mode == GameMode.SURVIVAL || mode == GameMode.ADVENTURE;
    }

    boolean authorized(Player player, ShopSettlement shop) {
        return player.isOnline() && canTrade(player.getGameMode()) && player.hasPermission(USE) && shop == plugin.active();
    }

    static ExecutionContext context(java.util.function.Predicate<String> permissions, AetherShopPlugin.Location location) {
        var context = ExecutionContext.create().withPermissions(permissions);
        context.setVar("resolved", location.stage() != null);
        if (location.stage() != null) context.setVar("stage", location.stage());
        return context;
    }

    Query query(Player actor, String key, Side side, int count, AetherShopPlugin.Location location) {
        return new Query(UUID.randomUUID(), actor.getUniqueId(), key, side, count, System.currentTimeMillis(),
                display.online(), location.stage());
    }

    boolean quote(Player player, String key, Side side, int count, boolean dialog, boolean maximum) {
        return request(player, key, side, count, dialog, maximum, false);
    }

    void chooseAmount(Player player, String key, Side side, int count) {
        request(player, key, side, count, true, false, true);
    }

    private boolean request(Player player, String key, Side side, int count, boolean dialog, boolean maximum, boolean picker) {
        var shop = plugin.active();
        if (shop == null || !authorized(player, shop)) {
            return views.decline(player, messages.render("unavailable"), dialog);
        }
        var snapshot = catalog.get();
        if (!snapshot.products().containsKey(key)) {
            return views.decline(player, messages.render("unknown-item", key), dialog);
        }
        var location = plugin.location(player);
        if (location == null) {
            return views.decline(player, messages.render("loading"), dialog);
        }
        var query = query(player, key, side, count, location);
        var session = sessions.require(query.player());
        session.remove(preview);
        session.set(requesting, query.operation());
        var reply = plugin.scheduler().replyTo(player);
        var data = pricing(shop, snapshot, query);
        java.util.function.Consumer<CompositePoolQuoter> show = quoter -> {
            if (!session.remove(requesting, query.operation())) return;
            present(player, shop, location, quoter, dialog, picker, maximum);
        };
        var rendered = dialog ? views.after(player, data, show)
                : data.thenCompose(value -> plugin.scheduler().supplyOnEntity(player, () -> {
                    show.accept(value);
                    return null;
                }));
        rendered.whenComplete((done, error) -> {
            session.remove(requesting, query.operation());
            if (error != null && session.onlinePlayer() == player) reply.accept(failure(error));
        });
        return true;
    }

    private void present(Player player, ShopSettlement shop, AetherShopPlugin.Location location,
                         CompositePoolQuoter quoter, boolean dialog, boolean picker, boolean maximum) {
        var session = sessions.require(player.getUniqueId());
        var snapshot = quoter.catalog();
        var key = quoter.query().key();
        if (snapshot != catalog.get() || !authorized(player, shop) || !location.equals(plugin.location(player))) {
            throw new StaleOffer(key);
        }
        var item = build(snapshot.products().get(key), player);
        var chosen = picker ? views.checkout.pick(player, quoter, location, item) : quoter;
        if (chosen == null) return;
        var price = saleQuantity(player, location, chosen, item, maximum, dialog);
        if (price == null) return;
        var next = prepare(player, shop, price, location, item, null);
        if (!eligible(shop, player, next) || session.get(requesting) != null) throw new StaleOffer(key);
        session.set(preview, next);
        if (!views.checkout.describe(player, next, item.effectiveName(), shop, dialog)) {
            session.remove(preview, next);
            throw new StaleOffer(key);
        }
    }

    CompletableFuture<CompositePoolQuoter> pricing(ShopSettlement shop, ShopCatalog snapshot, Query query) {
        return shop.io().supply(() -> shop.journal().pool().readSnapshot(s ->
                CompositePoolQuoter.load(s, snapshot, shop.ledger().currencies(), query)));
    }

    private @org.jspecify.annotations.Nullable CompositePoolQuoter saleQuantity(Player player, AetherShopPlugin.Location location,
                                                                    CompositePoolQuoter quoter, ItemStack item, boolean maximum, boolean dialog) {
        var query = quoter.query();
        if (query.count() > item.getMaxStackSize()) {
            views.reject(player, messages.render("quantity-limit", item.getMaxStackSize()), dialog);
            return null;
        }
        if (query.buy()) return quoter;
        int owned = InventoryOps.countMatching(player.getInventory(), ItemMatcher.exact(item));
        if (owned < query.count()) {
            views.reject(player, messages.render("missing-items", item.effectiveName(), query.count()), dialog);
            return null;
        }
        return maximum ? quoter.maximumSale(context(player::hasPermission, location),
                Math.min(item.getMaxStackSize(), owned)) : quoter;
    }

    Preview prepare(Player actor, ShopSettlement shop, CompositePoolQuoter quoter,
                    AetherShopPlugin.Location location, ItemStack item, @org.jspecify.annotations.Nullable String staged) {
        var query = quoter.query();
        if (!authorized(actor, shop) || !location.equals(plugin.location(actor))
                || quoter.catalog() != catalog.get() || query.count() > item.getMaxStackSize()) throw new StaleOffer(query.key());
        long revision = items.epoch();
        var policy = shop.ledger().routingPolicy();
        var offer = quoter.select(context(actor::hasPermission, location));
        item.setAmount(query.count());
        var payload = staged == null ? ShopItems.encode(item) : staged;
        if (PreTradeEvent.getHandlerList().getRegisteredListeners().length != 0) {
            var event = new PreTradeEvent(offer.quote());
            if (!event.callEvent()) throw new StaleOffer(query.key());
            offer = quoter.price(offer.plan(), event.factorBps());
        }
        var product = quoter.catalog().products().get(query.key());
        var order = new Order(offer.quote(), location.island(), offer.resources(), payload, policy,
                offer.quote().side() == Side.BUY ? product.onBuy() : product.onSell(),
                product.blackMarket() ? com.aether.gameplay.economy.TxChannel.BLACK_MARKET
                        : com.aether.gameplay.economy.TxChannel.SHOP);
        return new Preview(order, offer.plan(), location, revision, System.nanoTime(), offer.taxes());
    }

    void cancelQuote(Player player, UUID id) {
        var session = sessions.require(player.getUniqueId());
        var current = session.get(preview);
        if (current != null && current.order().quote().operation().equals(id)) session.remove(preview, current);
    }

    CompletableFuture<Receipt> confirm(ShopSettlement shop, Player player, UUID id) {
        var session = sessions.require(player.getUniqueId());
        var pending = session.get(preview);
        if (pending == null || !pending.order().quote().operation().equals(id) || !session.remove(preview, pending)
                || !eligible(shop, player, pending)) return completedFuture(new Receipt(messages.render("expired"), null, false));
        var order = pending.order();
        var quote = order.quote();
        var success = messages.render(quote.side() == Side.BUY ? "bought" : "sold",
                ShopItems.decode(order.payload()).effectiveName(), quote.quantity(), views.checkout.money(shop, quote.amounts()));
        return shop.trade(order, () -> inventory(player, () -> {
            if (!eligible(shop, player, pending)) return false;
            if (order.quote().side() == Side.BUY) return true;
            var stack = ShopItems.decode(order.payload());
            return InventoryOps.removeExact(player.getInventory(), ItemMatcher.exact(stack), stack.getAmount());
        })).thenCompose(intent -> receipt(shop, player, intent, order, success));
    }

    private CompletableFuture<Receipt> receipt(ShopSettlement shop, Player player, ShopIntent intent, Order order, Component success) {
        boolean settled = intent.phase() == ShopIntent.Phase.SETTLED;
        var id = intent.op().toString();
        var message = (settled ? success : messages.render("rejected")).append(messages.render("receipt")
                .hoverEvent(Component.text(id)).clickEvent(ClickEvent.copyToClipboard(id)));
        UUID ticket = intent.ids().delivery();
        if (ticket == null) {
            display.play(player, settled ? Cue.SUCCESS : Cue.NOTICE);
            return completedFuture(new Receipt(message, settled ? order : null, false));
        }
        return give(shop, player, ticket).thenApply(done -> new Receipt(
                message.appendNewline().append(deliveryNote(player, done, settled)), settled ? order : null, !done));
    }

    boolean eligible(ShopSettlement shop, Player player, Preview preview) {
        var order = preview.order();
        var quote = order.quote();
        return authorized(player, shop) && quote.player().equals(player.getUniqueId())
                && System.nanoTime() - preview.created() <= TimeUnit.SECONDS.toNanos(30)
                && catalog.get().epoch().equals(quote.catalogEpoch()) && items.epoch() == preview.itemEpoch()
                && preview.location().equals(plugin.location(player)) && order.policy() == shop.ledger().routingPolicy()
                && preview.plan().id().equals(quote.planId()) && System.currentTimeMillis() < order.resources().expires()
                && preview.plan().allows(context(player::hasPermission, preview.location()), quote.side() == Side.BUY, quote.quantity());
    }

    void deliverPurchase(UUID owner, UUID ticket) {
        var shop = plugin.active();
        var player = sessions.onlinePlayer(owner);
        if (shop == null || player == null) return;
        views.reply(player, give(shop, player, ticket).thenApply(done -> {
            display.play(player, done ? Cue.SUCCESS : Cue.NOTICE);
            return done ? messages.render("box-delivered") : inbox("box-mail");
        }));
    }

    CompletableFuture<Component> claim(ShopSettlement shop, Player player, UUID ticket) {
        return delivery(shop, player, ticket, true);
    }

    private CompletableFuture<Component> delivery(ShopSettlement shop, Player player, UUID ticket, boolean settled) {
        return give(shop, player, ticket).thenApply(done -> deliveryNote(player, done, settled));
    }

    private Component deliveryNote(Player player, boolean done, boolean settled) {
        display.play(player, done && settled ? Cue.SUCCESS : Cue.NOTICE);
        return done ? messages.render(settled ? "delivered" : "returned") : inbox("mail");
    }

    Component inbox(String key, Object... args) {
        return messages.render(key, args).clickEvent(ClickEvent.runCommand("/shop inbox"));
    }

    CompletableFuture<Component> collect(ShopSettlement shop, Player player) {
        var owner = player.getUniqueId();
        var session = sessions.require(owner);
        if (session.getAndSet(collecting, true) != null) return completedFuture(messages.render("collecting"));
        return shop.journal().items().readyForOwner(owner).thenCompose(rows -> {
            if (rows.isEmpty()) return completedFuture(messages.render("none"));
            var count = completedFuture(0);
            for (var row : rows) {
                count = count.thenCompose(n -> give(shop, player, row.id()).thenApply(done -> done ? n + 1 : n));
            }
            return count.thenApply(n -> {
                boolean complete = n == rows.size();
                display.play(player, complete ? Cue.SUCCESS : Cue.NOTICE);
                return inbox(complete ? "collected" : "collect-partial", n, rows.size());
            });
        }).whenComplete((v, error) -> session.remove(collecting));
    }

    private CompletableFuture<Boolean> give(ShopSettlement shop, Player player, UUID ticket) {
        return shop.claim(player.getUniqueId(), ticket, payload -> inventory(player, () -> {
            if (!authorized(player, shop)) return false;
            var item = ShopItems.decode(payload);
            var inv = player.getInventory();
            int quantity = item.getAmount();
            if (InventoryOps.availableSpace(inv, item) < quantity) return false;
            if (InventoryOps.insertAmount(inv, item, quantity) != 0) throw new IllegalStateException("Partial delivery " + ticket);
            return true;
        }));
    }

    CompletableFuture<Boolean> inventory(Player player, Supplier<Boolean> action) {
        var task = plugin.scheduler().supplyOnEntity(player, action);
        return task.exceptionallyCompose(error -> task.isCancelled()
                ? completedFuture(false) : CompletableFuture.failedFuture(error));
    }

    Component failure(Throwable error) {
        while (error instanceof java.util.concurrent.CompletionException && error.getCause() != null) error = error.getCause();
        if (error instanceof StaleOffer) return messages.render("expired");
        plugin.getSLF4JLogger().error("Shop operation failed", error);
        return inbox("failed");
    }
}

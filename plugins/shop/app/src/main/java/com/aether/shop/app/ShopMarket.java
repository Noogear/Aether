package com.aether.shop.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.math.MoneyMath128;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.Materials;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TxChannel;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.PreTradeEvent;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.app.CompositePoolQuoter.Query;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.domain.RecipeGraphEngine.Plan;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 会话只接受最后一次询价。读库不占用实体线程，事件只在玩家所属线程派发一次。 */
final class ShopMarket {
    record Preview(Order order, Plan plan, AetherShopPlugin.Location location, long itemEpoch, long created,
                   Map<CurrencyId, Long> taxes, int factorBps) {}
    record Receipt(Component message, @Nullable Order purchase, boolean inbox) {}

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

    boolean basket(Player player, boolean autoSelect) {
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
        return new SellBasketScreen(this, shop, player, location).open(autoSelect);
    }

    boolean authorized(Player player, ShopSettlement shop) {
        return shop == plugin.active() && ShopAccess.canTrade(player, display.options().trading().adminCreative());
    }

    int maxTradeQuantity(ItemStack item) {
        return Math.multiplyExact(Math.max(1, item.getMaxStackSize()), display.options().trading().maxTradeStacks());
    }

    String identify(ItemStack item) {
        String custom = items.identify(item);
        return custom == null ? item.getType().name() : custom;
    }

    @Nullable String matchSellable(Player player, ShopCatalog snapshot, ItemStack item) {
        if (item.isEmpty()) return null;
        String key = snapshot.sellByItem().get(identify(item));
        if (key == null || snapshot.plans().get(key).stream().noneMatch(Plan::safeSell)) return null;
        var product = snapshot.products().get(key);
        if (!product.visible(System.currentTimeMillis())) return null;
        return ItemMatcher.exact(build(product, player)).matches(item) ? key : null;
    }

    static ExecutionContext context(Predicate<String> permissions, AetherShopPlugin.Location location) {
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
        if (shop == null || !authorized(player, shop)) return views.decline(player, messages.render("unavailable"), dialog);
        var snapshot = catalog.get();
        if (!snapshot.products().containsKey(key)) return views.decline(player, messages.render("unknown-item", key), dialog);
        var location = plugin.location(player);
        if (location == null) return views.decline(player, messages.render("loading"), dialog);
        var query = query(player, key, side, count, location);
        var session = sessions.require(query.player());
        session.remove(preview);
        session.set(requesting, query.operation());
        var reply = plugin.scheduler().replyTo(player);
        var data = pricing(shop, snapshot, query);
        Consumer<CompositePoolQuoter> show = quoter -> {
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
        var next = prepare(player, shop, price, location, item);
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

    private @Nullable CompositePoolQuoter saleQuantity(Player player, AetherShopPlugin.Location location,
                                                       CompositePoolQuoter quoter, ItemStack item, boolean maximum, boolean dialog) {
        var query = quoter.query();
        int limit = maxTradeQuantity(item);
        if (query.count() > limit) {
            views.reject(player, messages.render("quantity-limit", limit), dialog);
            return null;
        }
        if (query.buy()) return quoter;
        int owned = InventoryOps.countMatching(player.getInventory(), ItemMatcher.exact(item));
        if (owned < query.count()) {
            views.reject(player, messages.render("missing-items", item.effectiveName(), query.count()), dialog);
            return null;
        }
        return maximum ? quoter.maximumSale(context(player::hasPermission, location), Math.min(limit, owned)) : quoter;
    }

    /** 首次询价：派发一次 PreTradeEvent，并经价差保护生成不可变预览。 */
    Preview prepare(Player actor, ShopSettlement shop, CompositePoolQuoter quoter,
                    AetherShopPlugin.Location location, ItemStack item) {
        var query = quoter.query();
        if (!authorized(actor, shop) || !location.equals(plugin.location(actor))
                || quoter.catalog() != catalog.get() || query.count() > maxTradeQuantity(item)) throw new StaleOffer(query.key());
        var ctx = context(actor::hasPermission, location);
        var offer = quoter.select(ctx);
        int factor = MoneyMath128.BPS_ONE;
        if (PreTradeEvent.getHandlerList().getRegisteredListeners().length != 0) {
            var event = new PreTradeEvent(offer.quote());
            if (!event.callEvent()) throw new StaleOffer(query.key());
            factor = event.factorBps();
            offer = quoter.priceChecked(ctx, offer.plan(), factor);
        }
        return buildPreview(shop, quoter, location, item, offer, factor);
    }

    /** 复用已确认的外部事件倍率重算报价（用于无感并发重试或求购拆分），绝不重复触发 PreTradeEvent。 */
    Preview reprice(Player actor, ShopSettlement shop, CompositePoolQuoter quoter,
                    AetherShopPlugin.Location location, ItemStack item, int factorBps) {
        var query = quoter.query();
        if (!authorized(actor, shop) || !location.equals(plugin.location(actor))
                || quoter.catalog() != catalog.get() || query.count() > maxTradeQuantity(item)) throw new StaleOffer(query.key());
        var ctx = context(actor::hasPermission, location);
        var base = quoter.select(ctx);
        var offer = factorBps == MoneyMath128.BPS_ONE ? base : quoter.priceChecked(ctx, base.plan(), factorBps);
        return buildPreview(shop, quoter, location, item, offer, factorBps);
    }

    private Preview buildPreview(ShopSettlement shop, CompositePoolQuoter quoter, AetherShopPlugin.Location location,
                                 ItemStack item, CompositePoolQuoter.Offer offer, int factorBps) {
        var product = quoter.catalog().products().get(quoter.query().key());
        var order = new Order(offer.quote(), location.island(), offer.resources(), ShopItems.encodeSample(item),
                shop.ledger().routingPolicy(),
                offer.quote().side() == Side.BUY ? product.onBuy() : product.onSell(),
                product.blackMarket() ? TxChannel.BLACK_MARKET : TxChannel.SHOP);
        return new Preview(order, offer.plan(), location, items.epoch(), System.nanoTime(), offer.taxes(), factorBps);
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
        var quote = pending.order().quote();
        var success = messages.render(quote.side() == Side.BUY ? "bought" : "sold",
                ShopItems.decodeSample(pending.order().sample()).effectiveName(), quote.quantity(),
                views.checkout.money(shop, quote.amounts()));
        return QuoteRetry.execute(this, shop, player, pending)
                .thenCompose(outcome -> receipt(shop, player, outcome.intent(), outcome.order(), success));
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
        return ShopDeliveries.give(this, shop, player, ticket).thenApply(done -> new Receipt(
                message.appendNewline().append(deliveryNote(player, done, settled)), settled ? order : null, !done));
    }

    boolean eligible(ShopSettlement shop, Player player, Preview preview) {
        var order = preview.order();
        var quote = order.quote();
        long ttlNanos = TimeUnit.SECONDS.toNanos(display.options().trading().quoteTtlSeconds());
        return authorized(player, shop) && quote.player().equals(player.getUniqueId())
                && System.nanoTime() - preview.created() <= ttlNanos
                && catalog.get().epoch().equals(quote.catalogEpoch()) && items.epoch() == preview.itemEpoch()
                && preview.location().equals(plugin.location(player)) && order.policy() == shop.ledger().routingPolicy()
                && preview.plan().id().equals(quote.planId()) && System.currentTimeMillis() < order.resources().expires()
                && preview.plan().allows(context(player::hasPermission, preview.location()), quote.side() == Side.BUY, quote.quantity());
    }

    void deliverPurchase(UUID owner, UUID ticket) { ShopDeliveries.deliverPurchase(this, owner, ticket); }

    CompletableFuture<Component> claim(ShopSettlement shop, Player player, UUID ticket) {
        return ShopDeliveries.give(this, shop, player, ticket).thenApply(done -> deliveryNote(player, done, true));
    }

    private Component deliveryNote(Player player, boolean done, boolean settled) {
        display.play(player, done && settled ? Cue.SUCCESS : Cue.NOTICE);
        return done ? messages.render(settled ? "delivered" : "returned") : inbox("mail");
    }

    Component inbox(String key, Object... args) {
        return messages.render(key, args).clickEvent(ClickEvent.runCommand("/shop inbox"));
    }

    CompletableFuture<Component> collect(ShopSettlement shop, Player player) {
        return ShopDeliveries.collect(this, shop, player, collecting);
    }

    CompletableFuture<Boolean> inventory(Player player, Supplier<Boolean> action) {
        var task = plugin.scheduler().supplyOnEntity(player, action);
        return task.exceptionallyCompose(error -> task.isCancelled()
                ? completedFuture(false) : CompletableFuture.failedFuture(error));
    }

    Component failure(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        if (error instanceof StaleOffer) return messages.render("expired");
        plugin.getSLF4JLogger().error("Shop operation failed", error);
        return inbox("failed");
    }
}

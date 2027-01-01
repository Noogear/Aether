package com.aether.shop.app;

import com.aether.core.kernel.ComponentContext;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.session.SessionKey;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.gameplay.player.ItemTransferLedger.Ticket;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import com.aether.shop.api.TradeBoard.Listing;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.aether.shop.api.ShopViewItems.appendLore;

/** 展示只取副本。报价、托管和取物均经市场的同一入口。 */
final class ShopViews {
    enum Panel {
        HUB, MARKET, FAVORITES, BOXES, QUANTITY, INBOX, CONTENTS, TRENDS, MANAGEMENT, AUCTIONS, ORDERS, MY_AUCTIONS, MY_ORDERS;

        String id() { return name().toLowerCase(Locale.ROOT); }

        boolean searchable() {
            return switch (this) {
                case MARKET, ORDERS, AUCTIONS, MY_ORDERS, MY_AUCTIONS, BOXES -> true;
                default -> false;
            };
        }
    }

    static final Map<String, Panel> PANEL_BY_ID = Arrays.stream(Panel.values())
            .collect(Collectors.toUnmodifiableMap(Panel::id, Function.identity()));
    static final List<String> PANELS = Arrays.stream(Panel.values()).map(Panel::id).toList();
    static final List<String> CONFIRMS = List.of("confirm", "list_lot", "place_order", "bid", "buyout",
            "fill", "revoke", "cancel_lot", "cancel_order");
    static final List<String> DIALOGS = List.of("result", "order_result", "favorite_edit");

    private final ViewCatalog views = new ViewCatalog("shop");
    final ShopCheckout checkout;
    final SessionKey<Component> problem;
    final ShopSearch search;
    private final ShopDialogs dialogs;
    private final MarketBrowser browser;
    private final ShopMarket market;
    private final AetherShopPlugin plugin;

    ShopViews(ShopMarket market, ComponentContext ctx) {
        this.market = market;
        plugin = market.plugin;
        checkout = new ShopCheckout(market, views, plugin.get(ViewNavHub.class));
        browser = new MarketBrowser(market, plugin);
        dialogs = new ShopDialogs(market);
        problem = market.sessions.keys().register("shop:problem", null, null, true, ctx.scope());
        search = new ShopSearch(market, browser, views, ctx);
        var scope = ctx.scope();
        var ids = new ArrayList<>(PANELS);
        ids.addAll(CONFIRMS);
        ids.addAll(DIALOGS);
        ids.addAll(ShopForms.FORMS.keySet());
        ctx.registerReloadable(ViewTemplates.registerLocalized(views, plugin, scope, this::render, ids.toArray(String[]::new)));
        var forms = new ShopForms(market);
        for (var form : ShopForms.Form.values()) {
            scope.own(views.register("submit_" + form.id(), null, request -> forms.submit(form, request)));
        }
        scope.own(views.register("collect", null, request -> {
            var player = request.viewer();
            var shop = plugin.active();
            if (shop == null || !market.authorized(player, shop)) return false;
            player.closeInventory();
            reply(player, market.collect(shop, player));
            return true;
        }));
        scope.own(views.register("basket", null, request -> market.basket(request.viewer(), false)));
        scope.own(views.register("accept_order", null, request ->
                market.desk.confirm(request.viewer(), UUID.fromString(request.args().get("id")))));
        scope.own(views.register("accept", null, checkout::accept));
        scope.own(views.register("dismiss_order", null, req -> {
            market.desk.cancel(req.viewer(), UUID.fromString(req.args().get("id")));
            return false;
        }));
        scope.own(views.register("cancel_quote", null, req -> {
            market.cancelQuote(req.viewer(), UUID.fromString(req.args().get("id")));
            return false;
        }));
        scope.own(views.register("change_amount", null, checkout::change));
        scope.own(views.register("repeat", null, req -> {
            var args = req.args();
            return market.quote(req.viewer(), args.get("product"), Side.valueOf(args.get("side")),
                    Integer.parseInt(args.get("quantity")), true, false);
        }));
    }

    static @Nullable Panel panel(@Nullable String id) { return id == null ? null : PANEL_BY_ID.get(id); }

    boolean isSearch(String menuId) { return menuId.equals(views.qualify("search")); }

    <T> CompletableFuture<Void> after(Player player, CompletableFuture<T> work, Consumer<T> show) {
        // 将异常和正常结果一起送回原会话，迟到的结果不能覆盖玩家已打开的新页面。
        var ready = work.<Runnable>handle((value, error) -> () -> {
            if (plugin.active() == null) return;
            if (error != null) {
                reject(player, market.failure(error), true);
                return;
            }
            try {
                show.accept(value);
            } catch (StaleOffer stale) {
                reject(player, market.messages.render("expired"), true);
            } catch (RuntimeException failure) {
                reject(player, market.failure(failure), true);
            }
        });
        var future = plugin.get(ViewNavHub.class).openAfter(player, plugin.scheduler(), ready, Runnable::run);
        future.whenComplete((done, error) -> {
            if (error != null && !future.isCancelled()) plugin.getSLF4JLogger().warn("Shop view transition failed", error);
        });
        return future;
    }

    boolean decline(Player player, Component message, boolean dialog) {
        player.sendMessage(message);
        if (dialog) market.sessions.require(player.getUniqueId()).set(problem, message);
        return false;
    }

    /** 统一表单/交易驳回提示：写入对话框错误栏、发送消息并播放提示音。 */
    int rejectForm(Player player, String key) {
        decline(player, market.messages.render(key), true);
        market.display.play(player, Cue.NOTICE);
        return 0;
    }

    void reject(Player player, Component message, boolean dialog) {
        decline(player, message, dialog);
        if (dialog) resumeForm(player);
    }

    void finishForm(Player player) {
        var nav = plugin.get(ViewNavHub.class);
        if (!nav.back(player.getUniqueId())) player.closeDialog();
    }

    void resumeForm(Player player) {
        var hub = plugin.get(ViewNavHub.class);
        var id = player.getUniqueId();
        var menu = hub.topSnapshot(id).menuId();
        String prefix = views.namespace() + ":";
        if (menu.startsWith(prefix) && views.viewTemplate(menu.substring(prefix.length()), player) instanceof DialogTemplate) {
            hub.reopenTop(id);
        }
    }

    boolean open(Player viewer, String page, Map<String, String> args) {
        return views.open(viewer, page, null, args);
    }

    boolean confirm(Player player, String dialog, UUID id, Component summary, String sample, int quantity, Component action) {
        return views.open(player, dialog, null, Map.of("id", id.toString(), "sample", sample,
                        "quantity", Integer.toString(quantity)),
                TextParams.ofComponents(Map.of("trade.summary", summary, "trade.action", action)), null);
    }

    record OrderResult(boolean done, Component message) {}

    void orderResult(Player player, String dialog, Listing row, CompletableFuture<OrderResult> work) {
        var nav = plugin.get(ViewNavHub.class);
        var id = player.getUniqueId();
        nav.discardTop(id, views.qualify(dialog));
        after(player, work, outcome -> {
            if (!outcome.done()) {
                nav.reopenTop(id);
                return;
            }
            nav.discardTop(id, views.qualify("bid_amount"));
            nav.discardTop(id, views.qualify("fill_amount"));
            nav.discardTop(id, views.qualify("auction_create"));
            nav.discardTop(id, views.qualify("order_create"));
            boolean auction = row.account() == Account.AUCTION;
            var args = Map.of("sample", row.terms().sample(),
                    "quantity", Integer.toString(auction ? row.terms().quantity() : 1),
                    "market", auction ? "auctions" : "orders",
                    "inbox", Boolean.toString(dialog.equals("buyout") || dialog.equals("cancel_lot")));
            views.open(player, "order_result", null, args,
                    TextParams.ofComponents(Map.of("trade.summary", outcome.message())), null);
        });
    }

    void reply(Player viewer, CompletableFuture<Component> work) {
        var reply = plugin.scheduler().replyTo(viewer);
        work.whenComplete((result, error) -> reply.accept(error == null ? result : market.failure(error)));
    }

    private boolean render(ViewCatalog.OpenRequest request) {
        var viewer = request.viewer();
        var shop = plugin.active();
        if (!viewer.hasPermission(ShopAccess.USE) || shop == null) return false;
        if (ShopForms.admin(request.shortId()) && !viewer.hasPermission(ShopAccess.ADMIN)) return false;
        var nav = plugin.get(ViewNavHub.class);
        var placeholders = plugin.get(PlaceholderService.class);
        if (request.template() instanceof DialogTemplate) return dialogs.render(request, shop);
        var snapshot = market.catalog.get();
        var panel = Objects.requireNonNull(panel(request.shortId()));
        var view = ContainerView.from(request).items(market.items).placeholders(placeholders).navHub(nav)
                .scheduler(plugin.scheduler());
        ViewDataSource source = switch (panel) {
            case HUB -> ViewDataSource.sync(_ -> hub(viewer));
            case TRENDS, MANAGEMENT -> ViewDataSource.syncSliced((ctx, offset, limit) ->
                    ViewDataSource.mapPage(snapshot.keys(), offset, limit, key ->
                            browser.information(viewer, snapshot, shop, key, panel == Panel.MANAGEMENT)));
            case FAVORITES -> search.page(viewer, shop, false, ShopSearch.Query.ALL);
            case BOXES -> search.page(viewer, shop, true, search.query(request));
            case MARKET -> browser.marketEntries(viewer, snapshot, shop, request.args().getOrDefault("query", ""));
            case AUCTIONS, ORDERS, MY_AUCTIONS, MY_ORDERS -> market.desk.page(viewer, request.shortId(), search.query(request));
            case QUANTITY -> browser.quantities(view, viewer, snapshot, shop, request.args().get("product"));
            case INBOX -> inbox(viewer, shop);
            case CONTENTS -> contents(request.args().get("sample"));
        };
        if (source == null) return false;
        view.arg("query", request.args().getOrDefault("query", "")).source("shop:entries", source);
        if (panel == Panel.INBOX) view.arg("batch", Integer.toString(ItemTransferLedger.PAGE_SIZE));
        boolean shown = view.open(viewer) != null;
        if (shown) market.display.play(viewer, Cue.OPEN);
        return shown;
    }

    private List<Entry> hub(Player player) {
        var links = new ArrayList<Entry>();
        links.add(link(player, Material.EMERALD, "market"));
        links.add(link(player, Material.SPYGLASS, "search"));
        links.add(link(player, Material.CHEST, "basket"));
        links.add(link(player, Material.ENDER_CHEST, "inbox"));
        links.add(link(player, Material.CLOCK, "trends"));
        if (market.desk.available(Account.AUCTION)) {
            links.add(link(player, Material.GOLD_INGOT, "auctions"));
            links.add(link(player, Material.ITEM_FRAME, "auction_create"));
        }
        if (market.desk.available(Account.BUY_ORDER)) {
            links.add(link(player, Material.BOOK, "orders"));
            links.add(link(player, Material.WRITABLE_BOOK, "order_create"));
        }
        links.add(link(player, Material.NETHER_STAR, "favorites"));
        if (plugin.containersAvailable()) {
            links.add(link(player, Material.CHEST_MINECART, "boxes"));
            links.add(Entry.extension(icon(player, Material.BARREL, "container"), click -> {
                if (click.action() != MenuClick.Action.LEFT) return;
                click.session().close();
                player.sendMessage(market.messages.render("container-help").clickEvent(ClickEvent.suggestCommand("/pshop ")));
            }));
        }
        if (player.hasPermission(ShopAccess.ADMIN)) links.add(link(player, Material.ANVIL, "management"));
        return links;
    }

    private ItemStack icon(Player player, Material type, String target) {
        return ItemFactory.of(type)
                .name(MessageBundle.localized(player, market.messages.render("hub-" + target)))
                .lore(MessageBundle.localized(player, market.messages.render("hint-" + target))).build();
    }

    private Entry link(Player player, Material type, String target) {
        return Entry.extension(icon(player, type, target), click -> {
            if (click.action() == MenuClick.Action.LEFT) open(click.viewer(), target, Map.of());
        });
    }

    private ViewDataSource inbox(Player viewer, ShopSettlement shop) {
        var owner = viewer.getUniqueId();
        return ViewDataSource.async((context, offset, limit) -> shop.journal().items().readyForOwner(owner, offset, limit)
                .thenCompose(rows -> plugin.scheduler().supplyOnEntity(viewer, () ->
                        ShopViewItems.page(rows, row -> ticket(viewer, row, shop)))));
    }

    private Entry ticket(Player viewer, Ticket row, ShopSettlement shop) {
        var bundle = ShopItems.decodeBundle(row.payload());
        var item = bundle.preview();
        boolean preview = previewable(item);
        var hints = new ArrayList<Component>(3);
        if (bundle.quantity() > item.getAmount()) hints.add(market.messages.render("inbox-quantity", bundle.quantity()));
        hints.add(market.messages.render("claim-hint"));
        if (preview) hints.add(market.messages.render("inspect-hint"));
        appendLore(viewer, item, hints);
        return Entry.extension(item, click -> {
            var player = click.viewer();
            if (click.action() == MenuClick.Action.LEFT) {
                click.session().close();
                reply(player, market.claim(shop, player, row.id()));
            } else if (click.action() == MenuClick.Action.SHIFT_RIGHT && preview) {
                open(player, "contents", Map.of("sample", bundle.samplePayload()));
            }
        });
    }

    static boolean previewable(ItemStack item) {
        return item.hasData(DataComponentTypes.CONTAINER) || item.hasData(DataComponentTypes.BUNDLE_CONTENTS);
    }

    private ViewDataSource contents(String sample) {
        var item = ShopItems.decodeSample(sample);
        var container = item.getData(DataComponentTypes.CONTAINER);
        var bundle = item.getData(DataComponentTypes.BUNDLE_CONTENTS);
        List<ItemStack> stacks = container != null ? container.contents() : bundle == null ? List.of() : bundle.contents();
        var visible = stacks.stream().filter(stack -> !stack.isEmpty()).toList();
        return ViewDataSource.syncSliced((ctx, offset, limit) ->
                ViewDataSource.mapPage(visible, offset, limit, stack -> Entry.of(stack.clone(), Map.of())));
    }
}

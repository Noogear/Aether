package com.aether.shop.addon.playershop;

import com.aether.core.kernel.ComponentContext;
import com.aether.core.math.MoneyMath128;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 会话只保留报价、版本与锁定税率，不保留跨 tick 的库存引用。 */
final class BoxViews {
    private record Quote(UUID id, Box box, boolean buying, int amount, int taxPpm, long created) {}

    private final PlayerShopPlugin plugin;
    private final BoxIndex index;
    private final MessageBundle text;
    private final ShopSounds sounds;
    private final SessionRegistry sessions;
    private final SessionKey<Quote> quote;
    private final SessionKey<Component> problem;
    private final BoxManager manager;
    private final ViewCatalog views = new ViewCatalog("playershop");

    BoxViews(PlayerShopPlugin plugin, BoxIndex index, MessageBundle text, ShopSounds sounds, ComponentContext ctx) {
        this.plugin = plugin;
        this.index = index;
        this.text = text;
        this.sounds = sounds;
        sessions = plugin.get(SessionRegistry.class);
        problem = sessions.keys().register("playershop:problem", null, null, true, ctx.scope());
        manager = new BoxManager(plugin, index, text, this);
        manager.register(ctx, views);
        quote = sessions.keys().register("playershop:quote", null, null, true, ctx.scope());
        ctx.registerReloadable(ViewTemplates.registerLocalized(views, plugin, ctx.scope(), this::render,
                "store", "amount", "prices", "confirm", "remove", "manager", "history", "result"));
        // 一次性确认无论成交还是过期都已消费。返回 false 会让对话框重开同一张作废报价。
        ctx.scope().own(views.register("accept", null, req -> {
            confirm(req.viewer(), UUID.fromString(req.args().get("id")));
            return true;
        }));
        ctx.scope().own(views.register("dismantle", null, req -> {
            var player = req.viewer();
            var box = plugin.target(player);
            if (box != null && matches(req, box)) plugin.manage(player, box, "remove", 0, 0);
            else plugin.denied(player);
            return true;
        }));
        ctx.scope().own(views.register("cancel_quote", null, req -> {
            var session = sessions.require(req.viewer().getUniqueId());
            var current = session.get(quote);
            if (current != null && current.id().toString().equals(req.args().get("id"))) session.remove(quote, current);
            return false;
        }));
        ctx.scope().own(views.register("change", null, this::change));
        ctx.scope().own(views.register("edit", null, req -> submit(req, true)));
        ctx.scope().own(views.register("choose", null, req -> submit(req, false)));
        ctx.scope().own(views.register("back", null, req -> {
            var box = plugin.target(req.viewer());
            req.viewer().closeDialog();
            if (box != null) plugin.inspect(req.viewer(), box);
            else plugin.feedback(req.viewer(), "no-target");
            return true;
        }));
    }

    String qualify(String shortId) { return views.qualify(shortId); }

    static boolean matches(ViewCatalog.OpenRequest req, Box box) {
        return box.id().toString().equals(req.args().get("shop")) && Long.toString(box.version()).equals(req.args().get("version"));
    }

    private boolean submit(ViewCatalog.OpenRequest req, boolean edit) {
        var player = req.viewer();
        var args = req.args();
        var box = plugin.target(player);
        try {
            if (box == null || !matches(req, box)) {
                player.closeDialog();
                plugin.get(ViewNavHub.class).clear(player.getUniqueId());
                plugin.feedback(player, box == null ? "no-target" : "changed");
                return true;
            }
            if (edit) {
                int scale = plugin.get(EconomyLedgerService.class).currencies().require(box.terms().coin()).scale();
                return plugin.manage(player, box, "price", MoneyMath128.parseMinor(args.get("buy_price"), scale),
                        MoneyMath128.parseMinor(args.get("sell_price"), scale)) == 1;
            }
            return preview(player, box, "buy".equals(args.get("side")), Integer.parseInt(args.get("quantity"))) == 1;
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            plugin.feedback(player, edit ? "bad-money" : "bad-amount");
            return false;
        }
    }

    void feedback(Player player, Component message) {
        var id = player.getUniqueId();
        String menu = plugin.get(ViewNavHub.class).topSnapshot(id).menuId();
        if (menu.equals(views.qualify("prices")) || menu.equals(views.qualify("amount"))) {
            sessions.require(id).set(problem, message);
        }
    }

    void updated(Player player, Box box, CompletableFuture<Boolean> work) {
        var hub = plugin.get(ViewNavHub.class);
        var id = player.getUniqueId();
        String menu = hub.topSnapshot(id).menuId();
        if (!menu.equals(views.qualify("prices")) && !menu.equals(views.qualify("manager"))) return;
        hub.openAfter(player, plugin.scheduler(), work.handle((ok, error) -> error == null && ok), done -> {
            var target = plugin.online() ? plugin.target(player) : null;
            if (target == null || !target.id().equals(box.id()) || !plugin.owner(player, target) || plugin.blocked(target)) {
                hub.clear(id);
                player.closeDialog();
                return;
            }
            if (!done && target.equals(box)) {
                hub.reopenTop(id);
                return;
            }
            hub.discardTop(id, views.qualify("prices"));
            hub.discardTop(id, views.qualify("manager"));
            manager.open(player, target, views);
        });
    }

    void open(Player viewer, Box box) {
        if (index.isolated(box)) {
            viewer.sendMessage(text.render("isolated", box.id()));
            return;
        }
        views.open(viewer, "store", null, Map.of("shop", box.id().toString(), "version", Long.toString(box.version())));
    }

    private boolean render(ViewCatalog.OpenRequest req) {
        var viewer = req.viewer();
        if (!plugin.online() || !viewer.hasPermission(ShopAccess.USE)) return false;
        if (!req.shortId().equals("store")) return renderDialog(req, viewer);
        var box = plugin.target(viewer);
        if (box == null || !available(req, box)) return false;
        var owner = plugin.owner(viewer, box);
        if (!owner && !plugin.mayTrade(viewer, box)) return false;
        var view = ContainerView.from(req).initialLayout(owner ? "owner" : "customer")
                .items(plugin.get(ItemRegistry.class)).navHub(plugin.get(ViewNavHub.class))
                .placeholders(plugin.get(PlaceholderService.class)).scheduler(plugin.scheduler());
        new BoxPanel(plugin, index, text, this).panel(view, viewer, box, owner);
        boolean shown = view.open(viewer) != null;
        if (shown) sounds.play(viewer, Cue.OPEN);
        return shown;
    }

    private boolean renderDialog(ViewCatalog.OpenRequest req, Player viewer) {
        var dialog = ShopViewItems.form(req, sessions.require(viewer.getUniqueId()), problem)
                .items(plugin.get(ItemRegistry.class)).navHub(plugin.get(ViewNavHub.class))
                .placeholders(plugin.get(PlaceholderService.class)).scheduler(plugin.scheduler());
        if (req.shortId().equals("history")) return manager.history(dialog, req);
        var sample = ShopItems.decodeSample(req.args().get("sample"));
        int qty = req.args().containsKey("quantity") ? Math.max(1, Integer.parseInt(req.args().get("quantity"))) : 1;
        ShopViewItems.preview(dialog, new ShopItems.Bundle(sample, qty).preview());
        boolean shown = dialog.open(viewer) != null;
        if (shown) sounds.play(viewer, Cue.REVIEW);
        return shown;
    }

    private boolean available(ViewCatalog.OpenRequest req, Box box) {
        return matches(req, box) && !plugin.blocked(box) && !index.isolated(box);
    }

    void openManager(Player player, Box box) {
        if (!box.equals(plugin.target(player))) {
            plugin.feedback(player, "changed");
            return;
        }
        manager.open(player, box, views);
    }

    void openPrices(Player player, Box box) {
        if (!box.equals(plugin.target(player))) {
            plugin.feedback(player, "changed");
            return;
        }
        var currency = plugin.get(EconomyLedgerService.class).currencies().require(box.terms().coin());
        var sample = ShopItems.decodeSample(box.terms().sample());
        var header = text.render("sample", sample.effectiveName(), currency.id().code());
        views.open(player, "prices", null, Map.of("shop", box.id().toString(), "version", Long.toString(box.version()),
                "sample", box.terms().sample(), "quantity", "1",
                "buy_price", MoneyMath128.formatMinor(box.terms().buy(), currency.scale()),
                "sell_price", MoneyMath128.formatMinor(box.terms().sell(), currency.scale())),
                TextParams.ofComponents(Map.of("trade.summary", header)), null);
    }

    void openRemove(Player player, Box box) {
        if (!box.equals(plugin.target(player))) {
            plugin.feedback(player, "changed");
            return;
        }
        var currency = plugin.get(EconomyLedgerService.class).currencies().require(box.terms().coin());
        var sample = ShopItems.decodeSample(box.terms().sample());
        var header = text.render("sample", sample.effectiveName(), currency.id().code());
        views.open(player, "remove", null, Map.of("shop", box.id().toString(), "version", Long.toString(box.version()),
                "sample", box.terms().sample(), "quantity", "1"),
                TextParams.ofComponents(Map.of("trade.summary", header)), null);
    }

    private int maximum(Player player, Box box, boolean buying, ItemStack sample) {
        if (!box.equals(plugin.target(player)) || !index.trading(box) || plugin.blocked(box)
                || !plugin.mayTrade(player, box) || box.owner().equals(player.getUniqueId())) return 0;
        return BoxPanel.stock(index, box, player, sample, !buying, plugin.config().maxTradeQuantity(sample))
                .maximum(box.terms(), buying);
    }

    boolean choose(Player player, Box box, String side, int count) {
        boolean buying = side.equals("buy");
        var terms = box.terms();
        var sample = ShopItems.decodeSample(terms.sample());
        int max = maximum(player, box, buying, sample);
        if (max == 0) {
            plugin.feedback(player, "changed");
            return false;
        }
        if (max == 1) return preview(player, box, buying, 1) == 1;
        var currency = plugin.get(EconomyLedgerService.class).currencies().require(terms.coin());
        var summary = text.render("choose-" + side, sample.effectiveName(),
                currency.format(buying ? terms.buy() : terms.sell()), currency.id().code());
        return views.open(player, "amount", null, Map.of("shop", box.id().toString(), "version", Long.toString(box.version()),
                "side", side, "sample", terms.sample(), "quantity", Integer.toString(Math.min(count, max)),
                "maximum", Integer.toString(max)), TextParams.ofComponents(Map.of("trade.summary", summary)), null);
    }

    int preview(Player player, Box box, boolean buying, int amount) {
        var sample = ShopItems.decodeSample(box.terms().sample());
        long unit = buying ? box.terms().buy() : box.terms().sell();
        if (!index.trading(box)) return plugin.feedback(player, "changed");
        if (!plugin.mayTrade(player, box) || box.owner().equals(player.getUniqueId())) return plugin.denied(player);
        if (unit == 0) return plugin.feedback(player, buying ? "buy-off" : "sell-off");
        int maxQty = plugin.config().maxTradeQuantity(sample);
        if (amount < 1 || amount > maxQty || unit > Long.MAX_VALUE / amount) {
            return plugin.feedback(player, "amount-limit", maxQty);
        }
        if (!hasStock(player, box, sample, buying, amount)) return 0;
        return offer(player, box, buying, amount, unit, sample);
    }

    private boolean hasStock(Player player, Box box, ItemStack sample, boolean buying, int amount) {
        var stock = BoxPanel.stock(index, box, player, sample, !buying, plugin.config().maxTradeQuantity(sample));
        int available = buying ? stock.count() : stock.space();
        if (available < amount) {
            plugin.feedback(player, buying ? "short-stock" : "short-space", available);
            return false;
        }
        if (!buying && stock.held() < amount) {
            plugin.feedback(player, "missing-items", sample.effectiveName(), amount);
            return false;
        }
        return true;
    }

    private int offer(Player player, Box box, boolean buying, int amount, long unit, ItemStack sample) {
        int taxPpm = plugin.config().taxPpm();
        var next = new Quote(UUID.randomUUID(), box, buying, amount, taxPpm, System.nanoTime());
        sessions.require(player.getUniqueId()).set(quote, next);
        var currency = plugin.get(EconomyLedgerService.class).currencies().require(box.terms().coin());
        long gross = unit * amount;
        long tax = PlayerShopConfig.tax(gross, taxPpm);
        long displayTotal = buying ? gross : gross - tax;
        var summary = text.render(buying ? "quote-buy" : "quote-sell", sample.effectiveName(), amount,
                currency.format(displayTotal), currency.id().code(), currency.format(unit));
        if (!buying && tax > 0) {
            summary = summary.appendNewline().append(text.render("included-tax", currency.format(tax), currency.id().code()));
        }
        var action = text.render(buying ? "pay-total" : "sell-total", currency.format(displayTotal), currency.id().code());
        plugin.get(ViewNavHub.class).discardTop(player.getUniqueId(), views.qualify("result"));
        boolean opened = views.open(player, "confirm", null, Map.of("id", next.id().toString(),
                        "shop", box.id().toString(), "version", Long.toString(box.version()), "side", buying ? "buy" : "sell",
                        "sample", box.terms().sample(), "quantity", Integer.toString(amount)),
                TextParams.ofComponents(Map.of("trade.summary", summary, "trade.action", action)), null);
        if (!opened) sessions.require(player.getUniqueId()).remove(quote, next);
        return opened ? 1 : 0;
    }

    void result(Player player, Box box, boolean buying, int amount, int taxPpm) {
        var terms = box.terms();
        var sample = ShopItems.decodeSample(terms.sample());
        var currency = plugin.get(EconomyLedgerService.class).currencies().require(terms.coin());
        int repeat = Math.min(amount, maximum(player, box, buying, sample));
        long gross = (buying ? terms.buy() : terms.sell()) * amount;
        long shown = buying ? gross : gross - PlayerShopConfig.tax(gross, taxPpm);
        var summary = text.render(buying ? "purchased" : "supplied", sample.effectiveName(), amount,
                currency.format(shown), terms.coin().code());
        views.open(player, "result", null, Map.of("shop", box.id().toString(), "version", Long.toString(box.version()),
                "quantity", Integer.toString(amount), "side", buying ? "buy" : "sell", "sample", terms.sample(),
                "repeat", Integer.toString(repeat), "inbox", Boolean.toString(buying)),
                TextParams.ofComponents(Map.of("trade.summary", summary,
                        "trade.repeat", text.render(buying ? "repeat-buy" : "repeat-sell", repeat))), null);
    }

    boolean change(ViewCatalog.OpenRequest req) {
        var player = req.viewer();
        var box = plugin.target(player);
        if (box == null || !available(req, box)) {
            plugin.feedback(player, "changed");
            return false;
        }
        var id = player.getUniqueId();
        var hub = plugin.get(ViewNavHub.class);
        if (hub.discardTop(id, views.qualify("confirm"))) {
            sessions.require(id).remove(quote);
            if (hub.topSnapshot(id).menuId().equals(views.qualify("amount"))) return hub.reopenTop(id);
        }
        return choose(player, box, req.args().get("side"), Integer.parseInt(req.args().get("quantity")));
    }

    int confirm(Player player, UUID id) {
        var session = sessions.require(player.getUniqueId());
        var q = session.get(quote);
        long ttlNanos = TimeUnit.SECONDS.toNanos(plugin.config().quoteTtlSeconds());
        if (q == null || !q.id().equals(id) || !session.remove(quote, q)
                || System.nanoTime() - q.created() > ttlNanos) return plugin.feedback(player, "expired");
        return plugin.confirm(player, q.box(), q.buying(), q.amount(), q.taxPpm());
    }
}

package com.aether.shop.addon.playershop;

import com.aether.core.kernel.ComponentContext;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.shop.api.ShopBookmarks;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopStorage;
import com.aether.shop.api.ShopViewItems;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 收藏页只展示已登记的店铺信息。所有现场操作都重新检查准星、版本、归属与保护权限。 */
record BoxManager(PlayerShopPlugin plugin, BoxIndex index, MessageBundle text, BoxViews store) implements ShopBookmarks.Directory {
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault());

    void register(ComponentContext ctx, ViewCatalog catalog) {
        var scope = ctx.scope();
        var bookmarks = plugin.get(ShopBookmarks.class);
        scope.own(bookmarks.bind(this));
        scope.own(catalog.register("inbox", null, req -> bookmarks.inbox(req.viewer())));
        scope.own(catalog.register("favorite", null, req -> {
            var box = plugin.target(req.viewer());
            if (box != null && BoxViews.matches(req, box) && plugin.mayTrade(req.viewer(), box)) {
                bookmarks.remember(req.viewer(), box.id(), ShopItems.decodeSample(box.terms().sample()));
            } else plugin.denied(req.viewer());
            return false;
        }));
        scope.own(catalog.register("owner_action", null, req -> {
            var viewer = req.viewer();
            var box = plugin.target(viewer);
            if (box == null || !BoxViews.matches(req, box) || !plugin.owner(viewer, box) || plugin.blocked(box)) {
                plugin.feedback(viewer, "changed");
                return false;
            }
            return action(viewer, box, req.args().get("action"));
        }));
    }

    private boolean action(Player viewer, Box box, String action) {
        return switch (action) {
            case "manager" -> {
                store.openManager(viewer, box);
                yield true;
            }
            case "prices" -> {
                store.openPrices(viewer, box);
                yield true;
            }
            case "remove" -> {
                store.openRemove(viewer, box);
                yield true;
            }
            case "pause", "resume", "stock" -> plugin.manage(viewer, box, action, box.terms().buy(), box.terms().sell()) == 1;
            default -> false;
        };
    }

    void open(Player viewer, Box box, ViewCatalog catalog) {
        if (!plugin.owner(viewer, box) || plugin.blocked(box) || !index.accessible(box)) {
            plugin.denied(viewer);
            return;
        }
        var terms = box.terms();
        var item = ShopItems.decodeSample(terms.sample());
        var inv = index.stock(box, viewer.getWorld());
        int count = InventoryOps.countMatching(inv, ItemMatcher.exact(item));
        int space = InventoryOps.availableSpace(inv, item);
        var info = item.effectiveName().appendNewline().append(plugin.prices(terms)).appendNewline()
                .append(text.render("stock", count, space));
        catalog.open(viewer, "manager", null, Map.of("sample", terms.sample(), "quantity", "1",
                "shop", box.id().toString(), "version", Long.toString(box.version()), "paused", Boolean.toString(terms.paused())),
                TextParams.ofComponents(Map.of("trade.summary", info)), null);
    }

    boolean history(DialogView dialog, ViewCatalog.OpenRequest req) {
        var player = req.viewer();
        var box = plugin.target(player);
        if (box == null || !BoxViews.matches(req, box) || !plugin.owner(player, box)) {
            plugin.denied(player);
            return false;
        }
        var storage = plugin.get(ShopStorage.class);
        dialog.source("playershop:history", ViewDataSource.async((ctx, offset, limit) -> {
            if (!plugin.online() || !plugin.owner(player, box)) {
                return CompletableFuture.completedFuture(ViewDataSource.PageResult.EMPTY);
            }
            return storage.boxHistory(box.id(), box.owner(), offset, limit).thenCompose(rows -> plugin.scheduler().supplyOnEntity(player, () -> {
                if (!plugin.online() || !plugin.owner(player, box)) return ViewDataSource.PageResult.EMPTY;
                return ShopViewItems.page(rows, row -> sale(player, box, row));
            }));
        }));
        return dialog.open(player) != null;
    }

    private Entry sale(Player player, Box box, ShopStorage.Sale sale) {
        var coin = plugin.get(EconomyLedgerService.class).currencies().require(box.terms().coin());
        var bundle = ShopItems.decodeBundle(sale.goods());
        long netOwner = sale.buying() ? sale.gross() - sale.tax() : sale.gross();
        var time = TIME_FORMAT.withLocale(player.locale()).format(Instant.ofEpochMilli(sale.time()));
        var line = text.render(sale.buying() ? "history-buy" : "history-sell", bundle.quantity(),
                coin.format(netOwner), coin.id().code(), time);
        return Entry.ofCustom(bundle.preview(), "", TextParams.ofComponents(Map.of("history.line", line)));
    }

    @Override public @Nullable ItemStack preview(Player player, UUID id) {
        var box = index.find(id);
        if (box == null || !plugin.online()) return null;
        var icon = ShopItems.decodeSample(box.terms().sample());
        var a = box.address();
        var location = text.render("location", a.x(), a.y(), a.z());
        ShopViewItems.appendLore(player, icon, List.of(plugin.prices(box.terms()), location, text.render("visit-hint")));
        return icon;
    }

    @Override public void visit(Player viewer, UUID id) {
        var box = index.find(id);
        if (box == null || !plugin.online()) {
            plugin.feedback(viewer, "changed");
            return;
        }
        if (box.equals(plugin.target(viewer))) plugin.inspect(viewer, box);
        else {
            var a = box.address();
            viewer.sendMessage(text.render("location", a.x(), a.y(), a.z()));
        }
    }
}

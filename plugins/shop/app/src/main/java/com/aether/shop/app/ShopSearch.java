package com.aether.shop.app;

import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopBookmarks;
import com.aether.shop.api.ShopItems;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewCatalog.OpenRequest;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 搜索结果和完整列表共享分页源。收藏不保存物品、价格、库存、订单或报价。 */
final class ShopSearch implements ShopBookmarks {
    private final ShopMarket market;
    private final MarketBrowser browser;
    private final ViewCatalog views;
    private final ViewNavHub nav;
    private volatile @Nullable Directory directory;

    ShopSearch(ShopMarket market, MarketBrowser browser, ViewCatalog views, ComponentContext ctx) {
        this.market = market;
        this.browser = browser;
        this.views = views;
        nav = market.plugin.get(ViewNavHub.class);
        var scope = ctx.scope();
        scope.own(views.register("search_hit", null, this::hit));
        scope.own(views.register("save_favorite", null, req -> {
            var kind = req.args().get("kind");
            var target = req.args().get("target");
            if (kind.equals("product")) {
                if (!market.catalog.get().products().containsKey(target)) return false;
            } else if (!searchable(kind)) return false;
            save(req.viewer(), kind, target, "");
            return false;
        }));
        scope.own(views.register("change_favorite", null, this::edit));
    }

    @Override public synchronized Registration bind(Directory next) {
        if (directory != null) throw new IllegalStateException("Duplicate box directory");
        directory = next;
        return () -> {
            synchronized (this) {
                if (directory == next) directory = null;
            }
        };
    }

    @Override public boolean inbox(Player viewer) { return market.views.open(viewer, "inbox", Map.of()); }

    @Override public void remember(Player viewer, UUID box, ItemStack sample) {
        save(viewer, "box", box.toString(), keywords(sample));
    }

    String keywords(ItemStack sample) {
        String material = sample.getType().name().toLowerCase(Locale.ROOT);
        String provider = market.items.identify(sample);
        var custom = sample.getData(io.papermc.paper.datacomponent.DataComponentTypes.CUSTOM_NAME);
        String label = custom == null ? "" : net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                .plainText().serialize(custom).toLowerCase(Locale.ROOT);
        return (provider == null ? material : provider) + " minecraft:" + material + " " + material.replace('_', ' ') + " " + label;
    }

    record Query(String text, List<String> aliases) {
        static final Query ALL = new Query("", List.of());

        String filter(boolean orders) {
            if (text.isEmpty()) return "";
            String ids = aliases.isEmpty() ? "" : " OR substr(keywords,1,instr(keywords,' ')-1) IN ("
                    + String.join(",", java.util.Collections.nCopies(aliases.size(), "?")) + ")";
            return " AND (instr(keywords,?)>0" + (orders ? " OR instr(id,?)>0" : "") + ids + ")";
        }

        int bind(com.aether.core.db.SqlParams p, int next, boolean orders) {
            if (text.isEmpty()) return next;
            p.setString(next++, text);
            if (orders) p.setString(next++, text);
            for (var alias : aliases) p.setString(next++, alias);
            return next;
        }
    }

    Query query(OpenRequest req) {
        String value = req.args().getOrDefault("query", "").strip().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return Query.ALL;
        var catalog = market.catalog.get();
        var ids = browser.matches(req.viewer(), catalog, value).stream()
                .map(key -> market.items.normalizeId(catalog.products().get(key).item())).distinct().toList();
        return new Query(market.items.normalizeId(value), ids);
    }

    private static boolean searchable(String scope) {
        var panel = ShopViews.panel(scope);
        return panel != null && panel.searchable();
    }

    boolean submit(Player player, Map<String, String> args) {
        String scope = args.get("scope");
        if (!searchable(scope)) return false;
        String query = args.getOrDefault("product", "").strip();
        if (query.length() > market.display.options().trading().searchMaxLength()) return false;
        return switch (args.getOrDefault("action", "preview")) {
            case "preview" -> {
                var criteria = Map.of("scope", scope, "query", query);
                yield market.views.open(player, "search", criteria);
            }
            case "all" -> market.views.open(player, scope, Map.of("query", query));
            case "save" -> {
                save(player, scope, query, "");
                yield false;
            }
            default -> false;
        };
    }

    boolean show(DialogView view, OpenRequest req, ShopSettlement shop) {
        var player = req.viewer();
        String scope = req.args().getOrDefault("scope", "market");
        String query = req.args().getOrDefault("query", "");
        if (!searchable(scope)) return false;
        view.arg("scope", scope).arg("query", query).arg("searched", Boolean.toString(!query.isBlank()));
        if (query.isBlank()) return present(view, player, List.of());
        ViewDataSource source = switch (scope) {
            case "market" -> browser.marketEntries(player, market.catalog.get(), shop, query);
            case "boxes" -> page(player, shop, true, query(req));
            default -> market.desk.page(player, scope, query(req));
        };
        var ctx = new ViewDataSource.Context(player, req.qualifiedId(), "", QueryFilterState.EMPTY.withQuery(query),
                req.args(), Map.of(), nav.topSnapshot(player.getUniqueId()));
        int limit = ((com.aether.engine.ui.view.dialog.DialogTemplate) req.template())
                .defaultPage().bodies().stream().filter(body -> "shop:hits".equals(body.sourceId()))
                .findFirst().orElseThrow().perPage();
        if (source instanceof ViewDataSource.Sync sync) return present(view, player, sync.loader().load(ctx, 0, limit).entries());
        var work = ((ViewDataSource.Async) source).loader().load(ctx, 0, limit);
        market.views.after(player, work, page -> present(view, player, page.entries()));
        return true;
    }

    static Entry hit(Player player, ItemStack sample, String target, List<Component> lines) {
        ShopViewItems.appendLore(player, sample, lines);
        var params = TextParams.layered(TextParams.ofMap(Map.of("search.id", target)),
                TextParams.ofComponents(Map.of("search.info", lines.getFirst())));
        return Entry.ofCustom(sample, "", params);
    }

    private boolean present(DialogView view, Player player, List<Entry> rows) {
        view.arg("found", Boolean.toString(!rows.isEmpty())).source("shop:hits", ViewDataSource.sync(_ -> rows));
        nav.discardTop(player.getUniqueId(), views.qualify("search"));
        var session = view.open(player);
        if (session != null) market.display.play(player, Cue.REVIEW);
        return session != null;
    }

    private boolean hit(OpenRequest req) {
        var player = req.viewer();
        String scope = req.args().get("scope");
        String key = req.args().get("target");
        if (!player.hasPermission(ShopAccess.USE) || !searchable(scope)) return false;
        if (scope.equals("market")) return market.views.open(player, "quantity", Map.of("product", key));
        if (scope.equals("boxes")) {
            long before = nav.epoch(player.getUniqueId());
            visit(player, UUID.fromString(key));
            return nav.epoch(player.getUniqueId()) != before;
        }
        return market.desk.inspect(player, scope, UUID.fromString(key));
    }

    private void save(Player player, String kind, String target, String keywords) {
        var shop = market.plugin.active();
        if (shop == null || !player.hasPermission(ShopAccess.USE)) return;
        var saved = new Favorites(shop.journal().pool()).save(player.getUniqueId(), kind, target, keywords);
        market.views.reply(player, saved.thenApply(added -> market.messages.render(added ? "saved" : "already-saved")));
    }

    ViewDataSource page(Player player, ShopSettlement shop, boolean boxes, Query query) {
        var store = new Favorites(shop.journal().pool());
        var id = player.getUniqueId();
        return ViewDataSource.async((ctx, offset, limit) -> store.page(id, boxes, query, offset, limit)
                .thenCompose(rows -> market.plugin.scheduler().supplyOnEntity(player, () ->
                        ShopViewItems.page(rows, pin -> icon(player, shop, pin, ctx, boxes)))));
    }

    private Entry icon(Player viewer, ShopSettlement shop, Favorites.Pin pin, ViewDataSource.Context ctx, boolean boxes) {
        var icon = resolve(viewer, shop, pin);
        boolean active = icon != null;
        if (icon == null) icon = ItemFactory.of(Material.BARRIER)
                .name(MessageBundle.localized(viewer, market.messages.render("saved-unavailable", pin.target()))).build();
        if (ctx.menuId().equals(views.qualify("search"))) return hit(viewer, icon, pin.target(), List.of(market.messages.render("shop-location")));
        ShopViewItems.appendLore(viewer, icon, List.of(market.messages.render("favorite-edit")));
        var sample = icon;
        return Entry.extension(icon, click -> {
            if (click.action() == MenuClick.Action.RIGHT) {
                market.views.open(viewer, "favorite_edit", Map.of("pin", Long.toString(pin.id()),
                        "boxes", Boolean.toString(boxes), "query", ctx.args().getOrDefault("query", ""),
                        "sample", ShopItems.encodeSample(sample)));
            } else if (active && click.action() == MenuClick.Action.LEFT) go(viewer, pin);
        });
    }

    private @Nullable ItemStack resolve(Player player, ShopSettlement shop, Favorites.Pin pin) {
        var catalog = market.catalog.get();
        var boxes = directory;
        return switch (pin.kind()) {
            case "box" -> boxes == null ? null : boxes.preview(player, UUID.fromString(pin.target()));
            case "product" -> {
                var product = catalog.products().get(pin.target());
                if (product == null || !product.visible(System.currentTimeMillis())) yield null;
                var sample = browser.sample(catalog, pin.target(), player);
                if (sample != null) ShopViewItems.appendLore(player, sample, browser.prices(catalog, shop, pin.target()));
                yield sample;
            }
            default -> {
                var name = market.messages.render("hub-" + pin.kind());
                var label = pin.target().isEmpty() ? name : market.messages.render("saved-query", name, pin.target());
                yield ItemFactory.of(Material.SPYGLASS).name(MessageBundle.localized(player, label)).build();
            }
        };
    }

    private void go(Player player, Favorites.Pin pin) {
        switch (pin.kind()) {
            case "box" -> visit(player, UUID.fromString(pin.target()));
            case "product" -> market.views.open(player, "quantity", Map.of("product", pin.target()));
            default -> {
                if (searchable(pin.kind())) market.views.open(player, pin.kind(), Map.of("query", pin.target()));
            }
        }
    }

    private void visit(Player viewer, UUID box) {
        var current = directory;
        if (current != null) current.visit(viewer, box);
    }

    private boolean edit(OpenRequest req) {
        var shop = market.plugin.active();
        var player = req.viewer();
        if (shop == null || !player.hasPermission(ShopAccess.USE)) return false;
        var id = player.getUniqueId();
        var work = new Favorites(shop.journal().pool()).change(id, Long.parseLong(req.args().get("pin")),
                Integer.parseInt(req.args().get("direction")), Boolean.parseBoolean(req.args().get("boxes")), query(req));
        market.views.after(player, work, done -> {
            if (!done) player.sendMessage(market.messages.render("favorite-boundary"));
            nav.back(id);
        });
        return true;
    }
}

package com.aether.shop.app;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopViewItems;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

import static com.aether.shop.api.ShopViewItems.appendLore;

/** 只为当前页构建物品。列表和数量面板共用同一份商品快照与点击语义。 */
record MarketBrowser(ShopMarket market, AetherShopPlugin plugin) {
    ViewDataSource marketEntries(Player viewer, ShopCatalog snapshot, ShopSettlement shop, String query) {
        var visible = matches(viewer, snapshot, query);
        return ViewDataSource.syncSliced((ctx, offset, limit) -> ViewDataSource.mapPage(visible,
                offset, limit, key -> product(viewer, snapshot, shop, key, market.views.isSearch(ctx.menuId()))));
    }

    List<String> matches(Player viewer, ShopCatalog snapshot, String query) {
        var filter = QueryFilterState.EMPTY.withQuery(query);
        var visible = new ArrayList<String>();
        long now = System.currentTimeMillis();
        for (var key : snapshot.keys()) {
            var product = snapshot.products().get(key);
            if (!product.visible(now)) continue;
            if (filter.matchesText(key) || filter.matchesText(product.item())
                    || filter.matchesText(market.messages.label(viewer, Map.of(), "alias-" + key, null))) visible.add(key);
        }
        return visible;
    }

    Entry information(Player viewer, ShopCatalog snapshot, ShopSettlement shop, String key, boolean edit) {
        var index = shop.journal().index();
        var icon = sample(snapshot, key, viewer);
        if (icon == null) return unavailable(viewer, key);
        var lines = new ArrayList<Component>();
        lines.add(market.messages.render("item-code", key));
        var source = snapshot.products().get(key).source();
        if (source != null) {
            if (!edit) addTrendDetails(lines, snapshot, shop, key, source, index);
            lines.add(market.messages.render("volume", index.volume(snapshot, key, true), index.volume(snapshot, key, false)));
            if (!edit) {
                var spark = index.sparkline(snapshot, key);
                if (!spark.isEmpty()) lines.add(market.messages.render("sparkline",
                        com.aether.engine.text.SafeMiniMessage.deserialize(com.aether.engine.text.SafeMiniMessage.SafeProfile.COLOR_BASIC, spark)));
            }
        }
        lines.add(Component.empty());
        lines.add(market.messages.render(edit ? "manage-hint" : "trend-hint"));
        if (edit && source != null) lines.add(market.messages.render("manage-simulate-hint"));
        appendLore(viewer, icon, lines);
        return Entry.extension(icon, click -> infoClick(click, snapshot, shop, key, edit));
    }

    private void addTrendDetails(List<Component> lines, ShopCatalog snapshot, ShopSettlement shop, String key,
                                 ShopCatalog.Source source, WorthIndex index) {
        int online = market.display.online();
        int ratio = index.priceRatioPercent(snapshot, key, online);
        if (ratio >= 0) lines.add(market.messages.render("price-ratio", ratio));
        lines.add(market.messages.render("stock-median", index.available(source), Math.round(source.model().median())));
    }

    private void infoClick(MenuClick click, ShopCatalog snapshot, ShopSettlement shop, String key, boolean edit) {
        var viewer = click.viewer();
        var act = click.action();
        if (act != MenuClick.Action.LEFT && !(edit && (act == MenuClick.Action.RIGHT || act == MenuClick.Action.SHIFT_LEFT))) return;
        if (snapshot != market.catalog.get()) viewer.sendMessage(market.messages.render("expired"));
        else if (!edit) market.views.reply(viewer, market.commands.contract(shop, key));
        else if (act == MenuClick.Action.SHIFT_LEFT) market.views.open(viewer, "simulate", Map.of("product", key));
        else market.views.open(viewer, act == MenuClick.Action.RIGHT ? "edit_sell" : "edit_buy", Map.of("product", key));
    }

    @org.jspecify.annotations.Nullable ItemStack sample(ShopCatalog snapshot, String key, Player viewer) {
        try {
            return market.build(snapshot.products().get(key), viewer);
        } catch (IllegalArgumentException error) {
            plugin.getSLF4JLogger().warn("Unavailable item {}", key, error);
            return null;
        }
    }

    private Entry unavailable(Player viewer, String key) {
        var message = market.messages.render("missing-product", key);
        return Entry.of(ItemFactory.of(Material.BARRIER).name(MessageBundle.localized(viewer, message)).build(), Map.of());
    }

    private Entry product(Player viewer, ShopCatalog snapshot, ShopSettlement shop, String key, boolean search) {
        var icon = sample(snapshot, key, viewer);
        if (icon == null) {
            var entry = unavailable(viewer, key);
            return search ? ShopSearch.hit(viewer, java.util.Objects.requireNonNull(entry.prototype()), key,
                    List.of(market.messages.render("missing-product", key))) : entry;
        }
        int cap = market.maxTradeQuantity(icon);
        int first = snapshot.minimumBatch(key, cap);
        var lines = prices(snapshot, shop, key);
        if (search) return ShopSearch.hit(viewer, icon, key, lines);
        lines.add(Component.empty());
        if (first > 0) {
            boolean canSell = snapshot.sellable(key, first);
            lines.add(canSell ? market.messages.render("trade-hint", first) : market.messages.render("purchase-hint"));
            lines.add(market.messages.render("quantity-hint", first));
            if (canSell || snapshot.saleBatch(key, cap, 0) > 0) lines.add(market.messages.render("max-hint"));
        } else lines.add(market.messages.render("no-batch"));
        appendLore(viewer, icon, lines);
        return Entry.extension(icon, click -> choose(click, snapshot, key, first));
    }

    List<Component> prices(ShopCatalog snapshot, ShopSettlement shop, String key) {
        var worth = shop.journal().index();
        var registry = shop.ledger().currencies();
        var online = market.display.online();
        var lines = new ArrayList<Component>();
        var buy = worth.reference(snapshot, key, Side.BUY, registry, online);
        var sell = worth.reference(snapshot, key, Side.SELL, registry, online);
        if (!buy.isEmpty()) lines.add(market.messages.render("base-buy", buy));
        if (!sell.isEmpty()) lines.add(market.messages.render("base-sell", sell));
        if (buy.isEmpty() && sell.isEmpty()) lines.add(market.messages.render("live-price"));
        var product = snapshot.products().get(key);
        if (product.source() != null && product.publicPrice(true, System.currentTimeMillis())) {
            long stock = worth.available(product.source());
            lines.add(stock == 0 ? market.messages.render("stock-empty") : market.messages.render("market-stock", stock));
        }
        lines.add(market.messages.render("item-code", key));
        return lines;
    }

    private void choose(MenuClick click, ShopCatalog snapshot, String key, int count) {
        var viewer = click.viewer();
        if (snapshot != market.catalog.get()) {
            viewer.sendMessage(market.messages.render("expired"));
            click.session().close();
            return;
        }
        if (count == 0) {
            viewer.sendMessage(market.messages.render("no-batch"));
            return;
        }
        if (click.action() == MenuClick.Action.LEFT) {
            market.views.open(viewer, "quantity", Map.of("product", key));
            return;
        }
        var side = switch (click.action()) {
            case SHIFT_LEFT -> Side.BUY;
            case RIGHT, SHIFT_RIGHT -> Side.SELL;
            default -> null;
        };
        if (side == null) return;
        if (side == Side.SELL && click.action() == MenuClick.Action.RIGHT && !snapshot.sellable(key, count)) {
            viewer.sendMessage(market.messages.render("buy-only"));
            return;
        }
        market.quote(viewer, key, side, count, true, click.action() == MenuClick.Action.SHIFT_RIGHT);
    }

    @org.jspecify.annotations.Nullable ViewDataSource quantities(
            ContainerView view, Player player, ShopCatalog catalog, ShopSettlement shop, String key) {
        var product = catalog.products().get(key);
        var template = product != null && product.visible(System.currentTimeMillis()) ? sample(catalog, key, player) : null;
        if (template == null) {
            player.sendMessage(market.messages.render("missing-product", key));
            return null;
        }
        int stackSize = template.getMaxStackSize();
        var counts = catalog.batches(key, market.maxTradeQuantity(template));
        if (counts.isEmpty()) {
            player.sendMessage(market.messages.render("no-batch"));
            return null;
        }
        var icon = template.clone();
        appendLore(player, icon, prices(catalog, shop, key));
        ShopViewItems.picker(view, icon, counts);
        var presets = presets(counts, stackSize);
        view.source("shop:presets", ViewDataSource.sync(_ -> presets));
        int stack = counts.previousSetBit(Math.min(stackSize, counts.length() - 1));
        int quickBuy = stack > 0 ? stack : counts.length() - 1;
        return ViewDataSource.sync(ctx -> {
            int count = ShopViewItems.amount(ctx);
            return List.of(direction(player, catalog, key, count, Side.BUY, quickBuy),
                    direction(player, catalog, key, count, Side.SELL, quickBuy));
        });
    }

    // 单组内取 1/8、1/4、1/2 组；多组时取 1 组、4 组、9 组（向下取整批，省略重合项）。
    private static List<Entry> presets(BitSet counts, int stackSize) {
        var result = new ArrayList<Entry>(3);
        int max = counts.length() - 1;
        int last = counts.nextSetBit(1);
        int[] targets = max > stackSize
                ? new int[]{stackSize, stackSize * 4, stackSize * 9}
                : new int[]{max / 8, max / 4, max / 2};
        for (int target : targets) {
            int amount = counts.previousSetBit(Math.min(max, target));
            if (amount <= last) {
                result.add(Entry.of(null, Map.of("qty.enabled", "false")));
            } else {
                result.add(Entry.of(ItemStack.of(Material.PAPER, Math.min(amount, 64)),
                        Map.of("qty.enabled", "true", "qty.target", Integer.toString(amount))));
                last = amount;
            }
        }
        return result;
    }

    private Entry direction(Player player, ShopCatalog catalog, String key, int count, Side side, int stack) {
        boolean buying = side == Side.BUY;
        if (!buying && !catalog.sellable(key, count)) {
            return Entry.of(ItemFactory.of(Material.GRAY_DYE)
                    .name(MessageBundle.localized(player, market.messages.render("sell-unavailable")))
                    .lore(MessageBundle.localized(player, market.messages.render("buy-only"))).build(), Map.of());
        }
        var button = ItemFactory.of(buying ? Material.EMERALD : Material.GOLD_INGOT)
                .name(MessageBundle.localized(player, market.messages.render(buying ? "buy-button" : "sell-button", count)))
                .lore(MessageBundle.localized(player, market.messages.render("quote-hint")),
                        MessageBundle.localized(player, market.messages.render("custom-hint")),
                        MessageBundle.localized(player, buying ? market.messages.render("stack-buy", stack)
                                : market.messages.render("stack-sell"))).build();
        return Entry.extension(button, click -> {
            if (catalog != market.catalog.get()) {
                player.sendMessage(market.messages.render("expired"));
                click.session().close();
            } else if (click.action() == MenuClick.Action.LEFT) {
                market.quote(player, key, side, count, true, false);
            } else if (click.action() == MenuClick.Action.SHIFT_LEFT) {
                market.quote(player, key, side, buying ? stack : 1, true, !buying);
            } else if (click.action() == MenuClick.Action.RIGHT) {
                market.chooseAmount(player, key, side, count);
            }
        });
    }

}

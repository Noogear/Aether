package com.aether.shop.addon.playershop;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopViewItems;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

/** 展示物品只取副本，实际可交易数量按顾客方向分别计算。 */
record BoxPanel(PlayerShopPlugin plugin, BoxIndex index, MessageBundle text, BoxViews views) {
    record Stock(int count, int space, int held, int maxQuantity) {
        int maximum(Box.Terms terms, boolean buying) {
            return buying ? limit(terms.buy(), count, maxQuantity)
                    : limit(terms.sell(), Math.min(space, held), maxQuantity);
        }
    }

    static Stock stock(BoxIndex index, Box box, Player viewer, ItemStack item, boolean selling, int maxQuantity) {
        var inventory = index.stock(box, viewer.getWorld());
        var matcher = ItemMatcher.exact(item);
        int held = selling && box.terms().sell() > 0 ? InventoryOps.countMatching(viewer.getInventory(), matcher) : 0;
        return new Stock(InventoryOps.countMatching(inventory, matcher), InventoryOps.availableSpace(inventory, item),
                held, maxQuantity);
    }

    void panel(ContainerView view, Player viewer, Box box, boolean owner) {
        var entries = new ArrayList<Entry>();
        var t = box.terms();
        var item = ShopItems.decodeSample(t.sample());
        var refresh = text.render("refresh");
        Runnable reload = () -> plugin.inspect(viewer, box);
        boolean trading = !owner && index.trading(box) && !box.owner().equals(viewer.getUniqueId());
        var inventory = stock(index, box, viewer, item, trading, plugin.config().maxTradeQuantity(item));
        int stock = inventory.count(), space = inventory.space();
        int buyMax = trading ? inventory.maximum(t, true) : 0;
        int sellMax = trading ? inventory.maximum(t, false) : 0;
        var prices = plugin.prices(t);
        var status = text.render("stock", stock, space);
        ShopViewItems.appendLore(viewer, item, List.of(prices, status));
        entries.add(ownerBadge(viewer, box, owner, reload));
        entries.add(button(viewer, stock == 0 ? Material.GRAY_DYE : Material.CHEST, status, refresh, reload));
        entries.add(button(viewer, Material.PAPER, prices, text.render("unit-hint"), reload));
        if (owner) {
            ownerActions(entries, viewer, box, reload);
            view.source("shop:sample", ViewDataSource.sync(_ -> List.of(Entry.of(item, Map.of()))));
        } else {
            if (!trading) entries.add(button(viewer, Material.BARRIER, text.render("closed"), refresh, reload));
            var quantities = new BitSet();
            quantities.set(1, Math.max(1, Math.max(buyMax, sellMax)) + 1);
            ShopViewItems.picker(view, item, quantities);
        }
        view.source("playershop:entries", ViewDataSource.sync(ctx -> {
            if (!trading) return entries;
            int count = ShopViewItems.amount(ctx);
            var result = new ArrayList<>(entries);
            result.add(direction(viewer, box, true, stock, count, buyMax));
            result.add(direction(viewer, box, false, space, count, sellMax));
            return result;
        }));
    }

    private Entry ownerBadge(Player viewer, Box box, boolean owner, Runnable reload) {
        var player = plugin.getServer().getPlayer(box.owner());
        var name = owner ? text.render("you") : player != null && viewer.canSee(player)
                ? Component.text(player.getName()) : text.render("offline", box.owner().toString().substring(0, 8));
        boolean paused = box.terms().paused();
        return button(viewer, paused ? Material.REDSTONE_TORCH : Material.NAME_TAG, text.render("owner", name),
                text.render(owner ? "owner-manage" : paused ? "paused-hint" : "open-hint"),
                owner ? () -> views.openManager(viewer, box) : reload);
    }

    static int limit(long unit, int available, int maxQuantity) {
        return unit == 0 ? 0 : (int) Math.min(Long.MAX_VALUE / unit, Math.min(available, maxQuantity));
    }

    private void ownerActions(List<Entry> entries, Player viewer, Box box, Runnable reload) {
        var t = box.terms();
        entries.add(button(viewer, Material.WRITABLE_BOOK, text.render("edit"), text.render("edit-hint"),
                () -> views.openPrices(viewer, box)));
        String action = t.paused() ? "resume" : "pause";
        entries.add(button(viewer, t.paused() ? Material.LIME_DYE : Material.LEVER, text.render(action), text.render(action + "-hint"),
                () -> plugin.manage(viewer, box, action, t.buy(), t.sell())));
        entries.add(t.paused() ? button(viewer, Material.BARREL, text.render("manage"), text.render("stock-hint"),
                () -> plugin.manage(viewer, box, "stock", t.buy(), t.sell()))
                : button(viewer, Material.GRAY_DYE, text.render("pause-first"), text.render("refresh"), reload));
        entries.add(button(viewer, Material.TNT, text.render("remove"), text.render("remove-hint"),
                () -> views.openRemove(viewer, box)));
    }

    private Entry direction(Player viewer, Box box, boolean buying, int available, int count, int maximum) {
        if (maximum == 0) {
            String key = unavailable(box.terms(), buying, available);
            return button(viewer, Material.GRAY_DYE, text.render(key), text.render("refresh"), () -> plugin.inspect(viewer, box));
        }
        String side = buying ? "buy" : "sell";
        var icon = tradeButton(viewer, box, buying, available, count, maximum);
        return Entry.extension(icon, click -> {
            if (click.action() == MenuClick.Action.RIGHT) views.choose(viewer, box, side, count);
            else if (click.action() == MenuClick.Action.SHIFT_LEFT) views.preview(viewer, box, buying, maximum);
            else if (click.action() == MenuClick.Action.LEFT && count <= maximum) views.preview(viewer, box, buying, count);
        });
    }

    static String unavailable(Box.Terms terms, boolean buying, int available) {
        if (buying) return terms.buy() == 0 ? "buy-off" : "sold-out";
        if (terms.sell() == 0) return "sell-off";
        return available == 0 ? "full" : "none-held";
    }

    private ItemStack tradeButton(Player viewer, Box box, boolean buying, int available, int count, int maximum) {
        boolean fits = count <= maximum;
        long unit = buying ? box.terms().buy() : box.terms().sell();
        long gross = unit * count;
        long shown = buying ? gross : gross - plugin.config().tax(gross);
        var currency = plugin.get(EconomyLedgerService.class).currencies().require(box.terms().coin());
        var label = fits ? text.render(buying ? "buy-button" : "sell-button", count, currency.format(shown), currency.id().code())
                : text.render(buying ? "limit-buy" : "limit-sell", maximum);
        var hint = fits ? text.render(buying ? "choose-stock" : "choose-space", available) : text.render("reduce-hint");
        return ItemFactory.of(fits ? (buying ? Material.EMERALD : Material.GOLD_INGOT) : Material.GRAY_DYE)
                .name(MessageBundle.localized(viewer, label))
                .lore(MessageBundle.localized(viewer, hint),
                        MessageBundle.localized(viewer, text.render("custom-hint")),
                        MessageBundle.localized(viewer, text.render("trade-max", maximum))).build();
    }

    private Entry button(Player viewer, Material type, Component title, Component hint, Runnable action) {
        var icon = ItemFactory.of(type).name(MessageBundle.localized(viewer, title))
                .lore(MessageBundle.localized(viewer, hint)).build();
        return Entry.extension(icon, click -> {
            if (click.action() != MenuClick.Action.LEFT) return;
            click.session().close();
            plugin.scheduler().deferOnEntity(click.viewer(), action, null);
        });
    }
}

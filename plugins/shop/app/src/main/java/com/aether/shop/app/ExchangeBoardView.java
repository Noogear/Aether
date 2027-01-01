package com.aether.shop.app;

import com.aether.core.math.MoneyMath128;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopViewItems;
import com.aether.shop.api.TradeBoard.Listing;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Map;

/** 拍卖行与求购列表的图标渲染、点击分派及通用辅助判断。 */
final class ExchangeBoardView {
    private ExchangeBoardView() {}

    static Entry icon(ExchangeDesk desk, ShopMarket market, MarketOrders board, Player player, Listing listing, boolean search) {
        var sample = ShopItems.decodeSample(listing.terms().sample());
        boolean lot = listing.account() == Account.AUCTION;
        var icon = lot ? new ShopItems.Bundle(sample, listing.terms().quantity()).preview() : sample;
        var text = desk.describe(board, listing);
        boolean own = listing.owner().equals(player.getUniqueId());
        boolean preview = ShopViews.previewable(icon);
        var lines = text.lines();
        if (search) return ShopSearch.hit(player, icon, listing.id().toString(), lines);
        lines.add(Component.empty());
        if (own) {
            lines.add(market.messages.render(listing.position().bidder() != null ? "lot-locked" : "cancel-hint"));
        } else if (lot) {
            lines.add(market.messages.render("bid-hint", text.money(board.minimumBid(listing))));
            lines.add(market.messages.render("bid-custom"));
            if (listing.terms().buyout() > 0) lines.add(market.messages.render("buyout-hint"));
        } else {
            lines.add(market.messages.render("order-hint"));
            lines.add(market.messages.render("order-custom"));
        }
        if (preview) lines.add(market.messages.render("inspect-hint"));
        ShopViewItems.appendLore(player, icon, lines);
        return Entry.extension(icon, click -> select(desk, market, board, listing, player, click.action(), preview));
    }

    static void select(ExchangeDesk desk, ShopMarket market, MarketOrders board, Listing listing, Player player,
                       MenuClick.Action action, boolean preview) {
        if (!desk.isActiveBoard(board, listing.account())) {
            player.sendMessage(market.messages.render("market-closed"));
            return;
        }
        if (action == MenuClick.Action.SHIFT_RIGHT) {
            if (preview) market.views.open(player, "contents", Map.of("sample", listing.terms().sample()));
            return;
        }
        if (listing.owner().equals(player.getUniqueId())) {
            if (action == MenuClick.Action.LEFT) desk.prompt(board, player, listing, ExchangeAction.CANCEL, 0);
            return;
        }
        selectOffer(desk, market, board, listing, player, action);
    }

    static void selectOffer(ExchangeDesk desk, ShopMarket market, MarketOrders board, Listing listing, Player player,
                            MenuClick.Action action) {
        boolean auction = listing.account() == Account.AUCTION;
        if (action == MenuClick.Action.SHIFT_LEFT) {
            if (auction) {
                var coin = desk.describe(board, listing).currency();
                long floor = board.minimumBid(listing);
                market.views.open(player, "bid_amount", Map.of("id", listing.id().toString(), "currency", coin.id().code(),
                        "sample", listing.terms().sample(), "quantity", Integer.toString(listing.terms().quantity()),
                        "minimum", MoneyMath128.formatMinor(floor, coin.scale()),
                        "floor", Long.toString(floor), "ceiling", Long.toString(listing.terms().buyout())));
            } else {
                var hand = player.getInventory().getItemInMainHand();
                int limit = Math.min(hand.getAmount(), listing.position().remaining());
                if (!matches(hand, listing, limit)) market.views.rejectForm(player, "wrong-item");
                else if (limit == 1) desk.prompt(board, player, listing, ExchangeAction.FILL, 1);
                else market.views.open(player, "fill_amount", Map.of("id", listing.id().toString(),
                        "sample", listing.terms().sample(), "maximum", Integer.toString(limit),
                        "remaining", Integer.toString(listing.position().remaining())));
            }
        } else if (auction && action == MenuClick.Action.RIGHT) {
            if (listing.terms().buyout() == 0) player.sendMessage(market.messages.render("no-buyout"));
            else desk.prompt(board, player, listing, ExchangeAction.BUY, 0);
        } else if (action == MenuClick.Action.LEFT) {
            if (auction) desk.prompt(board, player, listing, ExchangeAction.BID, board.minimumBid(listing));
            else desk.prompt(board, player, listing, ExchangeAction.FILL,
                    Math.min(listing.position().remaining(), player.getInventory().getItemInMainHand().getAmount()));
        }
    }

    static boolean matches(ItemStack hand, Listing row, long value) {
        return value > 0 && value <= hand.getAmount() && value <= row.position().remaining()
                && ItemMatcher.exact(ShopItems.decodeSample(row.terms().sample())).matches(hand);
    }

    static String failureKey(Listing row, ExchangeAction action) {
        if (action == ExchangeAction.CANCEL && row.position().bidder() != null) return "lot-locked";
        return action == ExchangeAction.FILL ? "wrong-item" : "order-changed";
    }

    static String dialog(Listing row, ExchangeAction action) {
        return switch (action) {
            case BID -> "bid";
            case BUY -> "buyout";
            case FILL -> "fill";
            case REVOKE -> "revoke";
            case CANCEL -> row.account() == Account.AUCTION ? "cancel_lot" : "cancel_order";
        };
    }
}

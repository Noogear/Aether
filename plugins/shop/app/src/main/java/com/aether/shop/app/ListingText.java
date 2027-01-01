package com.aether.shop.app;

import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.TradeBoard.Listing;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 同一份挂牌快照同时供物品说明与确认页使用，冻结金额、上架手续费和本次到手额分开显示。 */
record ListingText(MessageBundle text, Listing row, CurrencySpec currency, long listingFee, long antiSnipeSeconds) {
    List<Component> lines() {
        var terms = row.terms();
        var pos = row.position();
        var lines = new ArrayList<Component>();
        if (row.account() == Account.AUCTION) {
            lines.add(text.render("auction-start", terms.quantity(), money(terms.price())));
            if (pos.bidder() != null) lines.add(text.render("auction-current", money(pos.reserved())));
            lines.add(terms.buyout() == 0 ? text.render("no-buyout") : text.render("buyout-price", money(terms.buyout())));
        } else {
            long reserved = pos.version() == 0 ? Math.multiplyExact(terms.price(), terms.quantity()) : pos.reserved();
            lines.add(text.render("order-price", money(terms.price()), pos.remaining(), terms.quantity()));
            lines.add(text.render("order-fund", money(reserved)));
        }
        if (terms.taxPpm() == 0) lines.add(text.render("time-only", remaining()));
        else lines.add(text.render("terms", BigDecimal.valueOf(terms.taxPpm(), 4).stripTrailingZeros().toPlainString(), remaining()));
        return lines;
    }

    Component describe(String dialog, long amount) {
        var lines = lines();
        if (dialog.equals("fill")) {
            long gross = Math.multiplyExact(amount, row.terms().price());
            lines.add(text.render("order-amount", amount, money(gross), money(gross - row.terms().tax(gross))));
        } else if (dialog.equals("bid") || dialog.equals("buyout")) {
            lines.add(text.render("your-bid", money(amount)));
        } else if (dialog.equals("list_lot") && listingFee > 0) {
            lines.add(text.render("listing-fee", money(listingFee)));
        }
        if (dialog.equals("bid")) {
            lines.add(antiSnipeSeconds > 0 ? text.render("effect-bid", antiSnipeSeconds) : text.render("effect-bid-fixed"));
        } else {
            lines.add(text.render("effect-" + dialog));
        }
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    Component action(String dialog, long amount) {
        var t = row.terms();
        if (dialog.equals("place_order")) {
            return text.render("accept-place_order", money(Math.multiplyExact(t.price(), t.quantity())));
        }
        if (dialog.equals("list_lot")) {
            return listingFee > 0 ? text.render("accept-list_lot_fee", money(listingFee)) : text.render("accept-list_lot");
        }
        return switch (dialog) {
            case "bid", "buyout" -> text.render("accept-" + dialog, money(amount));
            case "fill" -> {
                long gross = Math.multiplyExact(amount, t.price());
                yield text.render("accept-fill", money(gross - t.tax(gross)));
            }
            default -> text.render("accept-" + dialog);
        };
    }

    Component money(long value) {
        return text.render("money", currency.format(value), currency.id().code());
    }

    private Component remaining() {
        long seconds = TimeUnit.MILLISECONDS.toSeconds(Math.max(0, row.position().expires() - System.currentTimeMillis()));
        if (seconds >= 86400) return text.render("time-days", seconds / 86400, seconds / 3600 % 24);
        if (seconds >= 3600) return text.render("time-hours", seconds / 3600, seconds / 60 % 60);
        if (seconds >= 60) return text.render("time-minutes", seconds / 60, seconds % 60);
        return text.render("time-seconds", seconds);
    }
}

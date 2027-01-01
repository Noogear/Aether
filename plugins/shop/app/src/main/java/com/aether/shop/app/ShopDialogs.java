package com.aether.shop.app;

import com.aether.core.math.MoneyMath128;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import org.bukkit.entity.Player;

import java.util.Base64;
import java.util.BitSet;
import java.util.Map;

/** 只将可选项、价格单位和物品副本投影到原生控件。提交时仍由对应市场验证。 */
record ShopDialogs(ShopMarket market) {
    boolean render(ViewCatalog.OpenRequest request, ShopSettlement shop) {
        var player = request.viewer();
        var plugin = market.plugin;
        var session = market.sessions.require(player.getUniqueId());
        var view = ShopViewItems.form(request, session, market.views.problem).items(market.items)
                .placeholders(plugin.get(PlaceholderService.class)).navHub(plugin.get(ViewNavHub.class)).scheduler(plugin.scheduler());
        String id = request.shortId();
        var args = request.args();
        if (args.containsKey("sample")) {
            var sample = ShopItems.decodeSample(args.get("sample"));
            int qty = args.containsKey("quantity") ? Math.max(1, Integer.parseInt(args.get("quantity"))) : 1;
            ShopViewItems.preview(view, new ShopItems.Bundle(sample, qty).preview());
        }
        var form = ShopForms.FORMS.get(id);
        switch (form) {
            case BUY_AMOUNT, SELL_AMOUNT -> ShopViewItems.amounts(view,
                    BitSet.valueOf(Base64.getDecoder().decode(args.get("amounts"))), Integer.parseInt(args.get("quantity")));
            case BID_AMOUNT -> bids(view, args, shop);
            case AUCTION_CREATE, ORDER_CREATE -> {
                if (!creation(view, player, shop, form)) return false;
            }
            case EDIT_BUY, EDIT_SELL, SIMULATE, CREATE_PRODUCT -> {
                if (form == ShopForms.Form.SIMULATE) view.arg("product", args.getOrDefault("product", ""));
                if (form == ShopForms.Form.CREATE_PRODUCT) {
                    var hand = player.getInventory().getItemInMainHand();
                    view.arg("item", hand.isEmpty() ? "" : market.identify(hand));
                }
                if (!currencies(view, player, shop, false)) return false;
            }
            case null -> {
                if (id.equals("result") || id.equals("order_result")) {
                    view.onBack(() -> market.views.open(player, args.getOrDefault("market", "market"), Map.of()));
                }
            }
            case SEARCH -> { return market.views.search.show(view, request, shop); }
            default -> { }
        }
        boolean shown = view.open(player) != null;
        if (shown) market.display.play(player, Cue.REVIEW);
        return shown;
    }

    private boolean creation(DialogView view, Player player, ShopSettlement shop, ShopForms.Form form) {
        var hand = player.getInventory().getItemInMainHand();
        if (hand.isEmpty()) {
            player.sendMessage(market.messages.render("empty-hand"));
            return false;
        }
        boolean auction = form == ShopForms.Form.AUCTION_CREATE;
        String held = auction ? ShopItems.encodeBundle(hand, hand.getAmount()) : ShopItems.encodeSample(hand);
        ShopViewItems.preview(view.arg("held", held), auction ? hand.clone() : hand.asOne());
        return currencies(view, player, shop, true);
    }

    private boolean currencies(DialogView view, Player player, ShopSettlement shop, boolean payable) {
        var registry = shop.ledger().currencies();
        var coins = registry.all().stream().filter(c -> !payable || c.rules().payable()).toList();
        if (coins.isEmpty()) {
            player.sendMessage(market.messages.render("currency-disabled"));
            return false;
        }
        var first = coins.contains(registry.primaryVault()) ? registry.primaryVault() : coins.getFirst();
        var choice = first.id().code();
        view.var("initial.currency", choice)
                .arg("multi", Boolean.toString(coins.size() > 1))
                .arg("fixed", coins.size() == 1 ? choice : "")
                .arg("currency_name", MessageBundle.plain(player, first.displayName()))
                .source("shop:currencies", ViewDataSource.sync(_ -> coins.stream().map(ShopDialogs::coin).toList()));
        return true;
    }

    private static Entry coin(CurrencySpec spec) {
        return Entry.ofCustom(null, "", TextParams.layered(TextParams.ofMap(Map.of("id", spec.id().code())),
                TextParams.ofComponents(Map.of("label", spec.displayName()))));
    }

    private void bids(DialogView view, Map<String, String> args, ShopSettlement shop) {
        var coin = shop.ledger().currencies().require(CurrencyId.of(args.get("currency")));
        var amounts = suggestions(Long.parseLong(args.get("floor")), Long.parseLong(args.get("ceiling")),
                market.display.options().orders().bidQuickStepsBps());
        var bids = amounts.longStream().mapToObj(value -> Entry.of(null, Map.of(
                "bid.value", MoneyMath128.formatMinor(value, coin.scale()), "bid.display", coin.format(value)))).toList();
        view.source("shop:bids", ViewDataSource.sync(_ -> bids));
    }

    // 最低出价及配置的加价幅度。按最小货币单位向上取整，一口价只出现一次。
    static LongList suggestions(long minimum, long buyout, IntList stepsBps) {
        if (minimum < 1 || buyout < 0 || buyout > 0 && minimum > buyout) throw new IllegalArgumentException("Invalid bid range");
        long ceiling = buyout == 0 ? Long.MAX_VALUE : buyout;
        var choices = new LongArrayList(1 + stepsBps.size());
        choices.add(minimum);
        for (int i = 0; i < stepsBps.size(); i++) {
            long extra = Math.max(1L, MoneyMath128.multiplyBps(minimum, stepsBps.getInt(i), MoneyMath128.Rounding.CEIL));
            long next = minimum + Math.min(extra, ceiling - minimum);
            if (next > choices.getLong(choices.size() - 1)) choices.add(next);
        }
        return choices;
    }
}

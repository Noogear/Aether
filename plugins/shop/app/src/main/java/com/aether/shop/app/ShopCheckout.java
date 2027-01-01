package com.aether.shop.app;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopItems;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 选择、确认和成交分别使用最新可选批次、不可变报价及已结算回执。 */
record ShopCheckout(ShopMarket market, ViewCatalog views, ViewNavHub nav) {
    private BitSet choices(Player player, CompositePoolQuoter quoter, AetherShopPlugin.Location location, ItemStack item) {
        int capacity = market.maxTradeQuantity(item);
        if (!quoter.query().buy()) {
            capacity = Math.min(capacity, InventoryOps.countMatching(player.getInventory(), ItemMatcher.exact(item)));
        }
        return quoter.amounts(ShopMarket.context(player::hasPermission, location), capacity);
    }

    @Nullable CompositePoolQuoter pick(Player player, CompositePoolQuoter quoter, AetherShopPlugin.Location location, ItemStack item) {
        var query = quoter.query();
        var allowed = choices(player, quoter, location, item);
        if (allowed.isEmpty()) {
            market.views.reject(player, market.messages.render(query.buy() ? "none-buy" : "none-sell"), true);
            return null;
        }
        if (allowed.cardinality() == 1) return quoter.withAmount(allowed.nextSetBit(1));
        var args = Map.of("product", query.key(), "sample", ShopItems.encodeSample(item),
                "quantity", Integer.toString(query.count()), "amounts", encode(allowed));
        if (!market.views.open(player, query.buy() ? "buy_amount" : "sell_amount", args)) throw new StaleOffer(query.key());
        return null;
    }

    static String encode(BitSet set) {
        return Base64.getEncoder().encodeToString(set.toByteArray());
    }

    Component money(ShopSettlement shop, Map<CurrencyId, Long> amounts) {
        return money(shop, amounts, 1);
    }

    private Component money(ShopSettlement shop, Map<CurrencyId, Long> amounts, int units) {
        var lines = new ArrayList<Component>(amounts.size());
        amounts.forEach((id, amount) -> lines.add(market.messages.render("money",
                shop.ledger().currencies().require(id).format(amount / units), id.code())));
        return Component.join(JoinConfiguration.separator(market.messages.render("plus")), lines);
    }

    boolean describe(Player player, ShopMarket.Preview preview, Component name, ShopSettlement shop, boolean dialog) {
        var order = preview.order();
        var q = order.quote();
        var text = market.messages;
        boolean buy = q.side() == Side.BUY;
        var total = money(shop, q.amounts());
        var mode = text.render(q.funding() == MarketQuote.FundingMode.WALLET_ONLY ? "wallet" : "routed");
        var summary = text.render(buy ? "quote-buy" : "quote-sell", name, q.quantity(), total, mode);
        if (q.quantity() > 1 && q.amounts().values().stream().allMatch(value -> value % q.quantity() == 0)) {
            summary = summary.appendNewline().append(text.render("average", money(shop, q.amounts(), q.quantity())));
        }
        if (!preview.taxes().isEmpty()) {
            summary = summary.appendNewline().append(text.render("included-tax", money(shop, preview.taxes())));
        }
        summary = summary.append(wallet(shop, q));
        if (!dialog) {
            player.sendMessage(summary.appendNewline().append(text.render("confirm",
                            market.display.options().trading().quoteTtlSeconds())
                    .clickEvent(ClickEvent.runCommand("/shop confirm " + q.operation()))));
            return true;
        }
        nav.discardTop(q.player(), views.qualify("result"));
        var args = Map.of("id", q.operation().toString(), "sample", order.sample(), "product", q.product(),
                "side", q.side().name(), "quantity", Integer.toString(q.quantity()));
        return views.open(player, "confirm", null, args, TextParams.ofComponents(Map.of("trade.summary", summary,
                "trade.action", text.render(buy ? "pay-total" : "sell-total", total))), null);
    }

    private Component wallet(ShopSettlement shop, MarketQuote q) {
        Component lines = Component.empty();
        for (var entry : q.amounts().entrySet()) {
            var id = entry.getKey();
            var current = shop.ledger().balanceIfReady(AccountId.player(q.player()), id);
            if (current == null) continue;
            var spec = shop.ledger().currencies().require(id);
            var balance = market.messages.render("balance", spec.format(current), id.code());
            if (q.funding() == MarketQuote.FundingMode.WALLET_ONLY && current >= entry.getValue()) {
                balance = balance.append(market.messages.render("balance-after", spec.format(current - entry.getValue())));
            }
            lines = lines.appendNewline().append(balance);
        }
        return lines;
    }

    boolean change(ViewCatalog.OpenRequest req) {
        var player = req.viewer();
        var args = req.args();
        var id = player.getUniqueId();
        if (nav.discardTop(id, views.qualify("confirm"))) {
            market.cancelQuote(player, UUID.fromString(args.get("id")));
            String parent = nav.topSnapshot(id).menuId();
            if (parent.equals(views.qualify("buy_amount")) || parent.equals(views.qualify("sell_amount"))) {
                return nav.reopenTop(id);
            }
        }
        market.chooseAmount(player, args.get("product"), Side.valueOf(args.get("side")), Integer.parseInt(args.get("quantity")));
        return true;
    }

    boolean accept(ViewCatalog.OpenRequest req) {
        var player = req.viewer();
        var shop = market.plugin.active();
        if (shop == null || !player.hasPermission(ShopAccess.USE)) return false;
        var work = market.confirm(shop, player, UUID.fromString(req.args().get("id")))
                .exceptionally(error -> new ShopMarket.Receipt(market.failure(error), null, false));
        var id = player.getUniqueId();
        nav.discardTop(id, views.qualify("confirm"));
        market.views.reply(player, work.thenApply(ShopMarket.Receipt::message));
        market.views.after(player, work, receipt -> {
            if (receipt.purchase() == null) {
                nav.reopenTop(id);
                return;
            }
            nav.discardTop(id, views.qualify("buy_amount"));
            nav.discardTop(id, views.qualify("sell_amount"));
            nav.discardTop(id, views.qualify("result"));
            result(player, shop, receipt);
        });
        return true;
    }

    private void result(Player player, ShopSettlement shop, ShopMarket.Receipt receipt) {
        var order = Objects.requireNonNull(receipt.purchase());
        var q = order.quote();
        var location = market.plugin.location(player);
        var catalog = market.catalog.get();
        if (location == null || !catalog.epoch().equals(q.catalogEpoch()) || !market.authorized(player, shop)) {
            showResult(player, receipt, 0);
            return;
        }
        var query = market.query(player, q.product(), q.side(), q.quantity(), location);
        var preview = repeatPricing(() -> market.pricing(shop, catalog, query),
                error -> market.plugin.getSLF4JLogger().warn("Repeat pricing unavailable for {}", q.operation(), error));
        market.views.after(player, preview, quoter -> {
            int count = 0;
            if (quoter != null && catalog == market.catalog.get() && location.equals(market.plugin.location(player))) {
                try {
                    var amounts = choices(player, quoter, location, ShopItems.decodeSample(order.sample()));
                    count = Math.max(0, amounts.previousSetBit(q.quantity()));
                } catch (RuntimeException error) {
                    market.plugin.getSLF4JLogger().warn("Repeat choices unavailable for {}", q.operation(), error);
                }
            }
            showResult(player, receipt, count);
        });
    }

    // 结算已结束。复购报价失败只禁用复购按钮，仍按原交易显示收据。
    static CompletableFuture<@Nullable CompositePoolQuoter> repeatPricing(
            Supplier<CompletableFuture<CompositePoolQuoter>> pricing, Consumer<Throwable> report) {
        return CompletableFuture.completedFuture(pricing).thenCompose(Supplier::get).exceptionally(error -> {
            report.accept(error);
            return null;
        });
    }

    private void showResult(Player player, ShopMarket.Receipt receipt, int count) {
        var order = Objects.requireNonNull(receipt.purchase());
        var q = order.quote();
        var args = Map.of("product", q.product(), "sample", order.sample(), "side", q.side().name(),
                "repeat", Integer.toString(count), "quantity", Integer.toString(q.quantity()),
                "inbox", Boolean.toString(receipt.inbox()));
        var label = market.messages.render(q.side() == Side.BUY ? "repeat-buy" : "repeat-sell", count);
        views.open(player, "result", null, args, TextParams.ofComponents(Map.of(
                "trade.summary", receipt.message(), "trade.repeat", label)), null);
    }
}

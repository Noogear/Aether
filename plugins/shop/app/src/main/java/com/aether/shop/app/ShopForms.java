package com.aether.shop.app;

import com.aether.shop.api.ShopItems;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopExtensions.Action;
import com.aether.shop.domain.EconomySimulator;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;

/** 输入框只生成请求，提交仍走命令使用的同一个报价、审批或管理入口。 */
record ShopForms(ShopMarket market) {
    enum Form {
        SEARCH, BUY_AMOUNT, SELL_AMOUNT, BID_AMOUNT, FILL_AMOUNT, AUCTION_CREATE,
        ORDER_CREATE, CLAIM_TICKET, EDIT_BUY, EDIT_SELL, SIMULATE, RELOAD_CATALOG;

        String id() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    static final Map<String, Form> FORMS = java.util.Arrays.stream(Form.values())
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Form::id, java.util.function.Function.identity()));

    static boolean admin(String form) {
        return switch (form) {
            case "management", "edit_buy", "edit_sell", "simulate", "reload_catalog" -> true;
            default -> false;
        };
    }

    boolean submit(Form form, ViewCatalog.OpenRequest request) {
        var viewer = request.viewer();
        var shop = market.plugin.active();
        if (shop == null || !viewer.hasPermission(ShopMarket.USE)
                || admin(form.id()) && !viewer.hasPermission("aethershop.admin")) return false;
        var args = request.args();
        try {
            if (admin(form.id())) {
                if (!manage(shop, viewer, form, args)) return false;
            } else switch (form) {
                case SEARCH -> { return market.views.search.submit(viewer, args); }
                case BUY_AMOUNT, SELL_AMOUNT -> {
                    return market.quote(viewer, value(args, "product"),
                        form == Form.BUY_AMOUNT ? Side.BUY : Side.SELL, positive(args, "quantity", 99), true, false);
                }
                case CLAIM_TICKET -> market.views.reply(viewer, market.claim(shop, viewer, UUID.fromString(value(args, "ticket"))));
                default -> { return exchange(shop, viewer, form, args); }
            }
            market.views.finishForm(viewer);
            return true;
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            var key = switch (form) {
                case BUY_AMOUNT, SELL_AMOUNT, FILL_AMOUNT -> "bad-count";
                case AUCTION_CREATE, ORDER_CREATE, BID_AMOUNT, EDIT_BUY, EDIT_SELL -> "bad-money";
                case CLAIM_TICKET -> "bad-ticket";
                default -> "invalid-input";
            };
            return invalid(viewer, key);
        }
    }

    private boolean invalid(Player viewer, String key) {
        var message = market.messages.render(key);
        market.sessions.require(viewer.getUniqueId()).set(market.views.problem, message);
        viewer.sendMessage(message);
        market.display.play(viewer, Cue.NOTICE);
        return false;
    }

    private boolean exchange(ShopSettlement shop, Player viewer, Form form, Map<String, String> args) {
        var desk = market.desk;
        if (form == Form.FILL_AMOUNT) return desk.request(Account.BUY_ORDER, viewer, Action.FILL,
                UUID.fromString(value(args, "id")), positive(args, "quantity", 99)) == 1;
        if (form == Form.AUCTION_CREATE || form == Form.ORDER_CREATE) {
            var item = viewer.getInventory().getItemInMainHand();
            if (item.isEmpty() || !ShopItems.decode(value(args, "held")).equals(form == Form.AUCTION_CREATE ? item : item.asOne())) {
                return invalid(viewer, "hand-changed");
            }
        }
        var currency = shop.ledger().currencies().require(CurrencyId.of(currency(args)));
        long amount = price(args, currency);
        return switch (form) {
            case BID_AMOUNT -> desk.request(Account.AUCTION, viewer, Action.BID, UUID.fromString(value(args, "id")), amount) == 1;
            case AUCTION_CREATE -> {
                boolean enabled = Boolean.parseBoolean(value(args, "enabled"));
                long cap = enabled ? MoneyMath128.parseMinor(value(args, "buyout"), currency.scale()) : 0;
                if (enabled && cap < amount) yield invalid(viewer, "bad-buyout");
                yield desk.create(Account.AUCTION, viewer, currency.id().code(), amount, cap, 1) == 1;
            }
            case ORDER_CREATE -> {
                int count;
                try {
                    count = positive(args, "quantity", 1_000_000);
                } catch (IllegalArgumentException error) {
                    yield invalid(viewer, "bad-order-count");
                }
                yield desk.create(Account.BUY_ORDER, viewer, currency.id().code(), amount, 0, count) == 1;
            }
            default -> false;
        };
    }

    private boolean manage(ShopSettlement shop, Player viewer, Form form, Map<String, String> args) {
        if (form == Form.RELOAD_CATALOG) {
            market.views.reply(viewer, market.commands.reload());
            return true;
        }
        String key = product(args);
        String coin = currency(args);
        if (form == Form.SIMULATE) {
            var product = market.catalog.get().products().get(key);
            var pool = product.source();
            if (pool == null || !pool.buy().containsKey(coin) || !pool.sell().containsKey(coin)
                    || pool.model().curve().requiresStage() || pool.model().shortageMs() != 0) {
                return invalid(viewer, "simulation-unsupported");
            }
            int scale = shop.ledger().currencies().require(com.aether.gameplay.economy.CurrencyId.of(coin)).scale();
            var run = new EconomySimulator.Scenario(positive(args, "population", 100), 168, 0.05, 42, pool.initial(), product.taxPpm());
            market.views.reply(viewer, shop.io().supply(() -> {
                var result = EconomySimulator.simulate(run, pool.model(), pool.buy().get(coin), pool.sell().get(coin), scale);
                return market.messages.render("simulation", key, coin, result.income(), result.expenses(),
                        result.p10(), result.p50(), result.p90());
            }));
        } else {
            var side = form == Form.EDIT_BUY ? Side.BUY : Side.SELL;
            var spec = shop.ledger().currencies().require(CurrencyId.of(coin));
            market.views.reply(viewer, market.commands.price(shop, new AdminShopEditor.Change(key, side, coin, price(args, spec))));
        }
        return true;
    }

    private String product(Map<String, String> args) {
        String key = value(args, "product");
        if (!market.catalog.get().products().containsKey(key)) throw new IllegalArgumentException("Unknown product");
        return key;
    }

    private static String currency(Map<String, String> args) {
        return value(args, args.getOrDefault("fixed", "").isEmpty() ? "currency" : "fixed");
    }

    private static String value(Map<String, String> args, String key) {
        var text = args.get(key);
        if (text == null || text.isBlank()) throw new IllegalArgumentException(key);
        return text.strip();
    }

    static long price(Map<String, String> args, CurrencySpec spec) {
        long price = MoneyMath128.parseMinor(value(args, "price"), spec.scale());
        if (price <= 0) throw new IllegalArgumentException("Expected positive price");
        return price;
    }

    static int positive(Map<String, String> args, String key, int max) {
        int n = Integer.parseInt(value(args, key));
        if (n <= 0 || n > max) throw new IllegalArgumentException(key);
        return n;
    }
}

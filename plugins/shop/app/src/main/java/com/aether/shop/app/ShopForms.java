package com.aether.shop.app;

import com.aether.core.math.MoneyMath128;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopItems;
import com.aether.shop.domain.EconomySimulator;
import org.bukkit.entity.Player;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 输入框只生成请求，提交仍走命令使用的同一个报价、审批或管理入口。 */
record ShopForms(ShopMarket market) {
    enum Form {
        SEARCH, BUY_AMOUNT, SELL_AMOUNT, BID_AMOUNT, FILL_AMOUNT, AUCTION_CREATE,
        ORDER_CREATE, CLAIM_TICKET, EDIT_BUY, EDIT_SELL, SIMULATE, RELOAD_CATALOG, CREATE_PRODUCT;

        String id() { return name().toLowerCase(Locale.ROOT); }
    }

    static final Map<String, Form> FORMS = Arrays.stream(Form.values())
            .collect(Collectors.toUnmodifiableMap(Form::id, Function.identity()));

    static boolean admin(String form) {
        return switch (form) {
            case "management", "edit_buy", "edit_sell", "simulate", "reload_catalog", "create_product" -> true;
            default -> false;
        };
    }

    boolean submit(Form form, ViewCatalog.OpenRequest request) {
        var viewer = request.viewer();
        var shop = market.plugin.active();
        if (shop == null || !viewer.hasPermission(ShopAccess.USE)
                || admin(form.id()) && !viewer.hasPermission(ShopAccess.ADMIN)) return false;
        var args = request.args();
        try {
            if (admin(form.id())) {
                if (!manage(shop, viewer, form, args)) return false;
            } else switch (form) {
                case SEARCH -> { return market.views.search.submit(viewer, args); }
                case BUY_AMOUNT, SELL_AMOUNT -> {
                    String key = product(args);
                    var sample = market.build(market.catalog.get().products().get(key), viewer);
                    return market.quote(viewer, key, form == Form.BUY_AMOUNT ? Side.BUY : Side.SELL,
                            positive(args, "quantity", market.maxTradeQuantity(sample)), true, false);
                }
                case CLAIM_TICKET -> market.views.reply(viewer, market.claim(shop, viewer, UUID.fromString(value(args, "ticket"))));
                default -> { return exchange(shop, viewer, form, args); }
            }
            market.views.finishForm(viewer);
            return true;
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            var key = switch (form) {
                case BUY_AMOUNT, SELL_AMOUNT, FILL_AMOUNT -> "bad-count";
                case AUCTION_CREATE, ORDER_CREATE, BID_AMOUNT, EDIT_BUY, EDIT_SELL, CREATE_PRODUCT -> "bad-money";
                case CLAIM_TICKET -> "bad-ticket";
                default -> "invalid-input";
            };
            return market.views.rejectForm(viewer, key) == 1;
        }
    }

    private boolean exchange(ShopSettlement shop, Player viewer, Form form, Map<String, String> args) {
        var desk = market.desk;
        if (form == Form.FILL_AMOUNT) {
            int maxFill = Math.max(1, viewer.getInventory().getItemInMainHand().getAmount());
            return desk.request(Account.BUY_ORDER, viewer, ExchangeAction.FILL,
                    UUID.fromString(value(args, "id")), positive(args, "quantity", maxFill)) == 1;
        }
        if ((form == Form.AUCTION_CREATE || form == Form.ORDER_CREATE) && !handMatches(viewer, form, args)) {
            return market.views.rejectForm(viewer, "hand-changed") == 1;
        }
        var currency = shop.ledger().currencies().require(CurrencyId.of(currency(args)));
        long amount = price(args, currency);
        return switch (form) {
            case BID_AMOUNT -> desk.request(Account.AUCTION, viewer, ExchangeAction.BID,
                    UUID.fromString(value(args, "id")), amount) == 1;
            case AUCTION_CREATE -> {
                boolean enabled = Boolean.parseBoolean(value(args, "enabled"));
                long cap = enabled ? MoneyMath128.parseMinor(value(args, "buyout"), currency.scale()) : 0;
                if (enabled && cap < amount) yield market.views.rejectForm(viewer, "bad-buyout") == 1;
                yield desk.create(Account.AUCTION, viewer, currency.id().code(), amount, cap, 1) == 1;
            }
            case ORDER_CREATE -> {
                int count;
                try {
                    count = positive(args, "quantity", ExchangeCommands.MAX_ORDER_QUANTITY);
                } catch (IllegalArgumentException error) {
                    yield market.views.rejectForm(viewer, "bad-order-count") == 1;
                }
                yield desk.create(Account.BUY_ORDER, viewer, currency.id().code(), amount, 0, count) == 1;
            }
            default -> false;
        };
    }

    private static boolean handMatches(Player viewer, Form form, Map<String, String> args) {
        var item = viewer.getInventory().getItemInMainHand();
        if (item.isEmpty()) return false;
        String current = form == Form.AUCTION_CREATE ? ShopItems.encodeBundle(item, item.getAmount()) : ShopItems.encodeSample(item);
        return current.equals(value(args, "held"));
    }

    private boolean manage(ShopSettlement shop, Player viewer, Form form, Map<String, String> args) {
        if (form == Form.RELOAD_CATALOG) {
            market.views.reply(viewer, market.commands.reload());
            return true;
        }
        String coin = currency(args);
        if (form == Form.CREATE_PRODUCT) {
            var spec = shop.ledger().currencies().require(CurrencyId.of(coin));
            long buy = MoneyMath128.parseMinor(value(args, "buy_price"), spec.scale());
            long sell = MoneyMath128.parseMinor(value(args, "sell_price"), spec.scale());
            long stock = Long.parseLong(value(args, "stock"));
            if (buy <= 0 || sell <= 0 || stock < 0 || ShopCatalog.spreadInverted(Map.of(coin, sell), Map.of(coin, buy))) {
                throw new IllegalArgumentException("Invalid product");
            }
            var created = new AdminShopEditor.NewProduct(value(args, "product"), value(args, "item"), coin, buy, sell, stock);
            market.views.reply(viewer, market.commands.addProduct(shop, created));
            return true;
        }
        String key = product(args);
        if (form == Form.SIMULATE) return runSimulation(shop, viewer, key, coin, args);
        var side = form == Form.EDIT_BUY ? Side.BUY : Side.SELL;
        var spec = shop.ledger().currencies().require(CurrencyId.of(coin));
        market.views.reply(viewer, market.commands.price(shop, new AdminShopEditor.Change(key, side, coin, price(args, spec))));
        return true;
    }

    private boolean runSimulation(ShopSettlement shop, Player viewer, String key, String coin, Map<String, String> args) {
        var product = market.catalog.get().products().get(key);
        var pool = product.source();
        if (pool == null || !pool.buy().containsKey(coin) || !pool.sell().containsKey(coin)) {
            return market.views.rejectForm(viewer, "simulation-unsupported") == 1;
        }
        var spec = shop.ledger().currencies().require(CurrencyId.of(coin));
        var policy = product.policy();
        var tiers = policy != null && policy.schedule() != null && policy.schedule().primary().equals(coin) ? policy.schedule() : null;
        var run = new EconomySimulator.Scenario(positive(args, "population", 100), 168, 0.05, 42, pool.initial(), product.taxPpm());
        market.views.reply(viewer, shop.io().supply(() -> {
            var res = EconomySimulator.simulate(run, pool.model(), pool.buy().get(coin), pool.sell().get(coin),
                    spec.scale(), tiers, 0);
            var base = market.messages.render("simulation", key, coin, res.income(), res.expenses(), res.p10(), res.p50(), res.p90());
            if (res.overflow().isEmpty()) return base;
            var text = res.overflow().stream().map(o -> o.currency() + "=" + o.amount())
                    .collect(Collectors.joining(", "));
            return base.appendNewline().append(market.messages.render("simulation-overflow", text));
        }));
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

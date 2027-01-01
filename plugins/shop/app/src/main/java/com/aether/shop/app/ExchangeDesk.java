package com.aether.shop.app;

import com.aether.shop.api.ShopItems;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.session.SessionKey;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PageResult;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import com.aether.shop.api.ShopExtensions;
import com.aether.shop.api.TradeBoard;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.api.TradeBoard.Position;
import com.aether.shop.api.TradeBoard.Terms;
import com.aether.shop.app.BasketSettlement.Held;
import com.aether.shop.app.BasketSettlement.StagedItem;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/** 所有确认令牌只存于发起人的在线会话，记录原订单版本、主手快照和操作号。 */
final class ExchangeDesk implements ShopExtensions {
    private record Services(ShopSettlement shop, EscrowJournal escrow) {}
    private record Pending(UUID token, long started, MarketOrders market, Listing listing, String dialog,
                           Supplier<CompletableFuture<Boolean>> action) {}
    private final ShopMarket market;
    private final SessionKey<Pending> pending;
    private final Map<Account, MarketSlot> slots = Map.of(Account.AUCTION, new MarketSlot(), Account.BUY_ORDER, new MarketSlot());
    private final CompletableFuture<Services> services = new CompletableFuture<>();

    ExchangeDesk(ShopMarket market, ComponentContext context) {
        this.market = market;
        pending = market.sessions.keys().register("shop:order", null, null, true, context.scope());
        context.scope().own(market.plugin.scheduler().runGlobalRepeating(200, 200, this::expire));
    }

    @Override public Registration mount(TradeBoard rules) {
        var slot = slots.get(rules.account());
        if (slot == null) throw new IllegalArgumentException("Not an order market");
        var registry = market.plugin.get(com.aether.core.db.SharedDatabaseRegistry.class);
        var currencies = market.plugin.get(com.aether.gameplay.economy.EconomyLedgerService.class).currencies();
        return slot.mount((previous, pending) -> {
            var validated = new CompletableFuture<Void>();
            pending.onClose(() -> validated.cancel(false));
            pending.own(registry.attachAsync("shop", handle -> previous.thenCompose(v -> pending.isClosed()
                    ? CompletableFuture.<Void>completedFuture(null)
                    : OrderJournal.validate(handle.pool(), rules, currencies)).whenComplete((v, error) -> {
                if (error == null) validated.complete(null);
                else validated.completeExceptionally(error);
            })));
            var started = validated.thenCombine(services, (v, env) -> {
                var db = env.shop().journal();
                return new MarketOrders(rules, new OrderJournal(db.pool(), db.items()), env.escrow(),
                        env.shop().resources(), () -> market.display.options().cap());
            });
            started.whenComplete((v, error) -> {
                if (error != null && !pending.isClosed()) market.plugin.getSLF4JLogger().error("Market unavailable {}", rules.account(), error);
            });
            return started;
        });
    }

    void ready(ShopSettlement shop, EscrowJournal escrow) {
        services.complete(new Services(shop, escrow));
    }

    private @Nullable MarketOrders board(Account key) {
        var slot = slots.get(key);
        var current = slot == null ? null : slot.current();
        return market.plugin.active() != null && current != null && current.escrow().available(key) ? current : null;
    }

    boolean available(Account account) { return board(account) != null; }

    @Nullable MarketOrders orders() { return board(Account.BUY_ORDER); }

    CompletableFuture<Boolean> submit(MarketOrders board, Supplier<CompletableFuture<Boolean>> action) {
        return slots.get(board.rules().account()).submit(board, action);
    }

    @Override public void commands(Account account, Commands dispatcher) {
        new ExchangeCommands(this, account).register(dispatcher, market.messages);
    }

    private void expire() {
        slots.forEach((key, slot) -> {
            var board = board(key);
            if (board == null || !slot.expiring.compareAndSet(false, true)) return;
            slot.submit(board, () -> board.book().expired(key).thenCompose(rows -> {
                var chain = CompletableFuture.<Void>completedFuture(null);
                for (var row : rows) chain = chain.thenCompose(v -> {
                    if (board != board(key)) return CompletableFuture.completedFuture(null);
                    return board.close(UUID.randomUUID(), row, null, false).handle((ok, error) -> {
                        if (Boolean.TRUE.equals(ok)) return CompletableFuture.<Void>completedFuture(null);
                        market.plugin.getSLF4JLogger().warn("Order expiry pending {}", row.id(), error);
                        return board.book().defer(row);
                    }).thenCompose(Function.identity());
                });
                return chain;
            })).whenComplete((v, error) -> {
                slot.expiring.set(false);
                if (error != null) market.plugin.getSLF4JLogger().error("Order expiry failed {}", key, error);
            });
        });
    }

    int browse(Account account, Player actor, boolean mine) {
        String page = account == Account.AUCTION ? "auctions" : "orders";
        return available(account) && market.views.open(actor, mine ? "my_" + page : page, Map.of()) ? 1 : 0;
    }

    ViewDataSource page(Player player, String id, ShopSearch.Query query) {
        var account = id.endsWith("auctions") ? Account.AUCTION : Account.BUY_ORDER;
        UUID mine = id.startsWith("my_") ? player.getUniqueId() : null;
        return ViewDataSource.async((ctx, offset, limit) -> {
            var board = board(account);
            if (board == null) return CompletableFuture.completedFuture(new PageResult(List.of(), 0, 0));
            return board.book().page(account, mine, query, offset, limit)
                    .thenCompose(rows -> market.plugin.scheduler().supplyOnEntity(player, () -> {
                        if (board != board(account)) return new PageResult(List.of(), 0, 0);
                        return ShopViewItems.page(rows, row -> icon(board, player, row, ctx.menuId().equals("shop:search")));
                    }));
        });
    }

    boolean inspect(Player player, String scope, UUID id) {
        var account = scope.endsWith("auctions") ? Account.AUCTION : Account.BUY_ORDER;
        var board = board(account);
        if (board == null) return false;
        market.views.after(player, board.book().get(account, id), row -> {
            if (board != board(account)) throw new StaleOffer(scope);
            if (row.owner().equals(player.getUniqueId())) {
                if (prompt(board, player, row, Action.CANCEL, 0) == 0) market.views.resumeForm(player);
            } else if (row.account() == Account.BUY_ORDER &&
                    !matches(player.getInventory().getItemInMainHand(), row, 1)) {
                reject(player, "wrong-item");
                market.views.resumeForm(player);
            } else selectOffer(board, row, player, MenuClick.Action.SHIFT_LEFT);
        });
        return true;
    }

    private Entry icon(MarketOrders board, Player player, Listing listing, boolean search) {
        var icon = ShopItems.decode(listing.terms().sample());
        var text = describe(listing);
        boolean own = listing.owner().equals(player.getUniqueId());
        boolean lot = listing.account() == Account.AUCTION;
        boolean preview = ShopViews.previewable(icon);
        var lines = text.lines();
        if (search) return ShopSearch.hit(player, icon, listing.id().toString(), lines);
        lines.add(Component.empty());
        if (own) {
            lines.add(market.messages.render(listing.position().bidder() != null ? "lot-locked" : "cancel-hint"));
        } else if (lot) {
            lines.add(market.messages.render("bid-hint", text.money(ListingText.minimum(listing))));
            lines.add(market.messages.render("bid-custom"));
            if (listing.terms().buyout() > 0) lines.add(market.messages.render("buyout-hint"));
        } else {
            lines.add(market.messages.render("order-hint"));
            lines.add(market.messages.render("order-custom"));
        }
        if (preview) lines.add(market.messages.render("inspect-hint"));
        ShopViewItems.appendLore(player, icon, lines);
        return Entry.extension(icon, click -> select(board, listing, player, click.action(), preview));
    }

    private void select(MarketOrders board, Listing listing, Player player, MenuClick.Action action, boolean preview) {
        if (board != board(listing.account())) {
            player.sendMessage(market.messages.render("market-closed"));
            return;
        }
        if (action == MenuClick.Action.SHIFT_RIGHT) {
            if (preview) market.views.open(player, "contents", Map.of("sample", listing.terms().sample()));
            return;
        }
        if (listing.owner().equals(player.getUniqueId())) {
            if (action == MenuClick.Action.LEFT) prompt(board, player, listing, Action.CANCEL, 0);
            return;
        }
        selectOffer(board, listing, player, action);
    }

    private void selectOffer(MarketOrders board, Listing listing, Player player, MenuClick.Action action) {
        boolean auction = listing.account() == Account.AUCTION;
        if (action == MenuClick.Action.SHIFT_LEFT) {
            if (auction) {
                var coin = describe(listing).currency();
                long floor = ListingText.minimum(listing);
                market.views.open(player, "bid_amount", Map.of("id", listing.id().toString(), "currency", coin.id().code(),
                        "sample", listing.terms().sample(), "minimum", MoneyMath128.formatMinor(floor, coin.scale()),
                        "floor", Long.toString(floor), "ceiling", Long.toString(listing.terms().buyout())));
            } else {
                var hand = player.getInventory().getItemInMainHand();
                int limit = Math.min(hand.getAmount(), listing.position().remaining());
                if (!matches(hand, listing, limit)) reject(player, "wrong-item");
                else if (limit == 1) prompt(board, player, listing, Action.FILL, 1);
                else market.views.open(player, "fill_amount", Map.of("id", listing.id().toString(),
                        "sample", listing.terms().sample(), "maximum", Integer.toString(limit),
                        "remaining", Integer.toString(listing.position().remaining())));
            }
        } else if (auction && action == MenuClick.Action.RIGHT) {
            if (listing.terms().buyout() == 0) player.sendMessage(market.messages.render("no-buyout"));
            else prompt(board, player, listing, Action.BUY, 0);
        } else if (action == MenuClick.Action.LEFT) {
            if (auction) prompt(board, player, listing, Action.BID, ListingText.minimum(listing));
            else prompt(board, player, listing, Action.FILL,
                    Math.min(listing.position().remaining(), player.getInventory().getItemInMainHand().getAmount()));
        }
    }

    private ListingText describe(Listing listing) {
        var coin = market.plugin.get(EconomyLedgerService.class).currencies().require(listing.terms().currency());
        return new ListingText(market.messages, listing, coin);
    }

    private int reject(Player player, String key) {
        var message = market.messages.render(key);
        market.sessions.require(player.getUniqueId()).set(market.views.problem, message);
        player.sendMessage(message);
        market.display.play(player, Cue.NOTICE);
        return 0;
    }

    int create(Account account, Player player, String currency, long price, long buyout, int count) {
        var shop = market.plugin.active();
        var board = board(account);
        var item = player.getInventory().getItemInMainHand().clone();
        if (shop == null || board == null) return reject(player, "market-closed");
        if (!market.authorized(player, shop)) return reject(player, "unavailable");
        if (item.isEmpty()) return reject(player, "empty-hand");
        try {
            var coin = shop.ledger().currencies().require(CurrencyId.of(currency));
            if (!coin.rules().payable()) return reject(player, "currency-disabled");
            boolean auction = account == Account.AUCTION;
            var t = new Terms(ShopItems.encode(auction ? item : item.asOne()), market.views.search.keywords(item),
                    coin.id(), price, buyout,
                    auction ? item.getAmount() : count, coin.rules().payTaxPpm());
            board.rules().validate(t);
            var position = new Position(0, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(market.display.options().duration()), t.quantity(), 0, null);
            var listing = new Listing(UUID.randomUUID(), account, player.getUniqueId(), t, position);
            var op = UUID.randomUUID();
            return show(board, player, listing, auction ? "list_lot" : "place_order", 0,
                    () -> auction ? withdraw(player, item, item.getAmount(), held -> board.create(op, listing, held))
                            : board.create(op, listing, null));
        } catch (IllegalArgumentException | ArithmeticException | StaleOffer error) {
            return reject(player, account == Account.AUCTION ? "bad-lot" : "bad-order");
        }
    }

    int request(Account account, Player player, Action action, UUID id, long value) {
        var board = board(account);
        if (board == null) return reject(player, "market-closed");
        market.views.after(player, board.book().get(account, id), row -> {
            if (prompt(board, player, row, action, value) == 0) market.views.resumeForm(player);
        });
        return 1;
    }

    private int prompt(MarketOrders board, Player player, Listing row, Action action, long value) {
        if (board != board(row.account())) return reject(player, "market-closed");
        UUID actor = player.getUniqueId();
        UUID op = UUID.randomUUID();
        var hand = player.getInventory().getItemInMainHand().clone();
        long amount = action == Action.BUY ? row.terms().buyout() : value;
        String dialog = dialog(row, action);
        try {
            if (action == Action.FILL) {
                board.validateFill(row, actor, Math.toIntExact(value));
                if (!matches(hand, row, value)) return reject(player, "wrong-item");
            } else if (action == Action.BUY || action == Action.BID) {
                var bid = board.validateBid(row, actor, amount);
                amount = bid.gross();
                if (bid.close()) dialog = "buyout";
            } else MarketOrders.validateWithdrawal(row, actor, canRevoke(player, action));
        } catch (StaleOffer | IllegalArgumentException | ArithmeticException stale) {
            return reject(player, failureKey(row, action));
        }
        long accepted = amount;
        return show(board, player, row, dialog, amount, () -> switch (action) {
            case BID, BUY -> board.bid(op, row, actor, accepted);
            case FILL -> withdraw(player, hand, (int) value, held -> board.fill(op, row, actor, (int) value, held));
            case CANCEL, REVOKE -> board.close(op, row, actor, canRevoke(player, action));
        });
    }

    private static boolean canRevoke(Player player, Action action) {
        return action == Action.REVOKE && player.hasPermission("aethershop.admin");
    }

    private static String failureKey(Listing row, Action action) {
        if (action == Action.CANCEL && row.position().bidder() != null) return "lot-locked";
        return action == Action.FILL ? "wrong-item" : "order-changed";
    }

    private static String dialog(Listing row, Action action) {
        return switch (action) {
            case BID -> "bid";
            case BUY -> "buyout";
            case FILL -> "fill";
            case REVOKE -> "revoke";
            case CANCEL -> row.account() == Account.AUCTION ? "cancel_lot" : "cancel_order";
        };
    }

    private static boolean matches(ItemStack hand, Listing row, long value) {
        return value > 0 && value <= hand.getAmount() && value <= row.position().remaining()
                && ItemMatcher.exact(ShopItems.decode(row.terms().sample())).matches(hand);
    }

    private int show(MarketOrders board, Player actor, Listing row, String dialog, long amount, Supplier<CompletableFuture<Boolean>> task) {
        var token = UUID.randomUUID();
        var session = market.sessions.require(actor.getUniqueId());
        var name = ShopItems.decode(row.terms().sample()).effectiveName();
        var summary = name.appendNewline().append(describe(row).describe(dialog, amount));
        session.set(pending, new Pending(token, System.nanoTime(), board, row, dialog, task));
        if (market.views.confirm(actor, dialog, token, summary, row.terms().sample(), describe(row).action(dialog, amount))) return 1;
        session.remove(pending);
        return 0;
    }

    void cancel(Player player, UUID token) {
        var session = market.sessions.require(player.getUniqueId());
        var task = session.get(pending);
        if (task != null && task.token().equals(token)) session.remove(pending, task);
    }

    boolean confirm(Player player, UUID token) {
        var session = market.sessions.require(player.getUniqueId());
        var task = session.get(pending);
        var shop = market.plugin.active();
        if (task == null || !task.token().equals(token) || !session.remove(pending, task) || shop == null
                || !market.authorized(player, shop) || System.nanoTime() - task.started() > TimeUnit.SECONDS.toNanos(30)
                || task.market() != board(task.listing().account())) {
            player.sendMessage(market.messages.render("expired"));
            return true;
        }
        var reply = market.plugin.scheduler().replyTo(player);
        var receipt = submit(task.market(), task.action()).thenApply(done -> {
            market.display.play(player, done ? Cue.SUCCESS : Cue.NOTICE);
            return new ShopViews.OrderResult(done, result(task, done));
        }).exceptionally(error -> new ShopViews.OrderResult(false, market.failure(error)));
        receipt.thenAccept(message -> reply.accept(message.message()));
        market.views.orderResult(player, task.dialog(), task.listing(), receipt);
        return true;
    }

    private Component result(Pending task, boolean done) {
        if (!done) return market.messages.render("rejected");
        var id = task.listing().id().toString();
        var message = market.messages.render("success-" + task.dialog());
        if (task.dialog().equals("buyout") || task.dialog().equals("cancel_lot")) {
            message = message.append(market.inbox("open-inbox"));
        }
        return message.append(market.messages.render("receipt").hoverEvent(Component.text(id))
                .clickEvent(net.kyori.adventure.text.event.ClickEvent.copyToClipboard(id)));
    }

    private CompletableFuture<Boolean> withdraw(Player player, ItemStack hand, int count,
                                                Function<Held, CompletableFuture<Boolean>> operation) {
        var shop = java.util.Objects.requireNonNull(market.plugin.active());
        var basket = new BasketSettlement(shop, player.getUniqueId());
        var stack = new StagedItem(UUID.randomUUID(), ShopItems.encode(hand.asQuantity(count)));
        return basket.acquire(List.of(stack), () -> market.inventory(player, () -> {
            var inventory = player.getInventory();
            if (!market.authorized(player, shop) || !inventory.getItemInMainHand().equals(hand)) return false;
            inventory.setItemInMainHand(hand.getAmount() == count ? null : hand.asQuantity(hand.getAmount() - count));
            return true;
        })).thenCompose(rows -> {
            if (rows.isEmpty()) return CompletableFuture.completedFuture(false);
            var held = rows.getFirst();
            return CompletableFuture.completedFuture(held).thenCompose(operation)
                    .exceptionallyCompose(error -> basket.release(held).thenCompose(v -> CompletableFuture.failedFuture(error)));
        });
    }
}

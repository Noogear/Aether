package com.aether.shop.app;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.session.SessionKey;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.PageResult;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopExtensions;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import com.aether.shop.api.TradeBoard;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.api.TradeBoard.Position;
import com.aether.shop.api.TradeBoard.Terms;
import com.aether.shop.app.BasketSettlement.Held;
import com.aether.shop.app.BasketSettlement.StagedItem;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    private long lastExpireAt;

    ExchangeDesk(ShopMarket market, ComponentContext context) {
        this.market = market;
        pending = market.sessions.keys().register("shop:order", null, null, true, context.scope());
        context.scope().own(market.plugin.scheduler().runGlobalRepeating(20, 20, this::expire));
    }

    @Override public Registration mount(TradeBoard rules) {
        var slot = slots.get(rules.account());
        if (slot == null) throw new IllegalArgumentException("Not an order market");
        var registry = market.plugin.get(SharedDatabaseRegistry.class);
        var currencies = market.plugin.get(EconomyLedgerService.class).currencies();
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
                        env.shop().resources(), () -> market.display.options().orders().cap());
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

    boolean isActiveBoard(MarketOrders current, Account account) { return current == board(account); }

    @Nullable MarketOrders orders() { return board(Account.BUY_ORDER); }

    CompletableFuture<Boolean> submit(MarketOrders board, Supplier<CompletableFuture<Boolean>> action) {
        return slots.get(board.rules().account()).submit(board, action);
    }

    @Override public void commands(Account account, Commands dispatcher) {
        new ExchangeCommands(this, account).register(dispatcher, market.messages);
    }

    private void expire() {
        long now = System.currentTimeMillis();
        long pollMs = TimeUnit.SECONDS.toMillis(market.display.options().orders().expirePollSeconds());
        if (now - lastExpireAt < pollMs) return;
        lastExpireAt = now;
        int backoff = market.display.options().orders().retryBackoffMinutes();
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
                        return board.book().defer(row, backoff);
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
                        return ShopViewItems.page(rows, row -> ExchangeBoardView.icon(this, market, board, player, row,
                                market.views.isSearch(ctx.menuId())));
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
                if (prompt(board, player, row, ExchangeAction.CANCEL, 0) == 0) market.views.resumeForm(player);
            } else if (row.account() == Account.BUY_ORDER &&
                    !ExchangeBoardView.matches(player.getInventory().getItemInMainHand(), row, 1)) {
                market.views.rejectForm(player, "wrong-item");
                market.views.resumeForm(player);
            } else ExchangeBoardView.selectOffer(this, market, board, row, player, MenuClick.Action.SHIFT_LEFT);
        });
        return true;
    }

    ListingText describe(MarketOrders board, Listing listing) {
        var coin = market.plugin.get(EconomyLedgerService.class).currencies().require(listing.terms().currency());
        boolean auction = listing.account() == Account.AUCTION;
        long fee = auction ? board.listingFee(listing.terms()) : 0L;
        long snipe = auction ? board.antiSnipeSeconds() : 0L;
        return new ListingText(market.messages, listing, coin, fee, snipe);
    }

    int create(Account account, Player player, String currency, long price, long buyout, int count) {
        var shop = market.plugin.active();
        var board = board(account);
        var item = player.getInventory().getItemInMainHand().clone();
        if (shop == null || board == null) return market.views.rejectForm(player, "market-closed");
        if (!market.authorized(player, shop)) return market.views.rejectForm(player, "unavailable");
        if (item.isEmpty()) return market.views.rejectForm(player, "empty-hand");
        try {
            var coin = shop.ledger().currencies().require(CurrencyId.of(currency));
            if (!coin.rules().payable()) return market.views.rejectForm(player, "currency-disabled");
            boolean auction = account == Account.AUCTION;
            var t = new Terms(ShopItems.encodeSample(item), market.views.search.keywords(item),
                    coin.id(), price, buyout, auction ? item.getAmount() : count, coin.rules().payTaxPpm());
            board.rules().validate(t);
            long expires = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(market.display.options().orders().duration());
            var listing = new Listing(UUID.randomUUID(), account, player.getUniqueId(), t,
                    new Position(0, expires, t.quantity(), 0, null));
            var op = UUID.randomUUID();
            return show(board, player, listing, auction ? "list_lot" : "place_order", 0,
                    () -> auction ? withdraw(player, item, item.getAmount(), held -> board.create(op, listing, held))
                            : board.create(op, listing, null));
        } catch (IllegalArgumentException | ArithmeticException | StaleOffer error) {
            return market.views.rejectForm(player, account == Account.AUCTION ? "bad-lot" : "bad-order");
        }
    }

    int request(Account account, Player player, ExchangeAction action, UUID id, long value) {
        var board = board(account);
        if (board == null) return market.views.rejectForm(player, "market-closed");
        market.views.after(player, board.book().get(account, id), row -> {
            if (prompt(board, player, row, action, value) == 0) market.views.resumeForm(player);
        });
        return 1;
    }

    int prompt(MarketOrders board, Player player, Listing row, ExchangeAction action, long value) {
        if (board != board(row.account())) return market.views.rejectForm(player, "market-closed");
        UUID actor = player.getUniqueId();
        UUID op = UUID.randomUUID();
        var hand = player.getInventory().getItemInMainHand().clone();
        long amount = action == ExchangeAction.BUY ? row.terms().buyout() : value;
        String dialog = ExchangeBoardView.dialog(row, action);
        try {
            if (action == ExchangeAction.FILL) {
                board.validateFill(row, actor, Math.toIntExact(value));
                if (!ExchangeBoardView.matches(hand, row, value)) return market.views.rejectForm(player, "wrong-item");
            } else if (action == ExchangeAction.BUY || action == ExchangeAction.BID) {
                var bid = board.validateBid(row, actor, amount);
                amount = bid.gross();
                if (bid.close()) dialog = "buyout";
            } else MarketOrders.validateWithdrawal(row, actor, canRevoke(player, action));
        } catch (StaleOffer | IllegalArgumentException | ArithmeticException stale) {
            return market.views.rejectForm(player, ExchangeBoardView.failureKey(row, action));
        }
        long accepted = amount;
        return show(board, player, row, dialog, amount, () -> switch (action) {
            case BID, BUY -> board.bid(op, row, actor, accepted);
            case FILL -> withdraw(player, hand, (int) value, held -> board.fill(op, row, actor, (int) value, held, null));
            case CANCEL, REVOKE -> board.close(op, row, actor, canRevoke(player, action));
        });
    }

    private static boolean canRevoke(Player player, ExchangeAction action) {
        return action == ExchangeAction.REVOKE && player.hasPermission(ShopAccess.ADMIN);
    }

    private int show(MarketOrders board, Player actor, Listing row, String dialog, long amount, Supplier<CompletableFuture<Boolean>> task) {
        var token = UUID.randomUUID();
        var session = market.sessions.require(actor.getUniqueId());
        var name = ShopItems.decodeSample(row.terms().sample()).effectiveName();
        var text = describe(board, row);
        var summary = name.appendNewline().append(text.describe(dialog, amount));
        int previewQty = row.account() == Account.AUCTION ? row.terms().quantity() : 1;
        session.set(pending, new Pending(token, System.nanoTime(), board, row, dialog, task));
        if (market.views.confirm(actor, dialog, token, summary, row.terms().sample(), previewQty, text.action(dialog, amount))) return 1;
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
        long ttlNanos = TimeUnit.SECONDS.toNanos(market.display.options().trading().quoteTtlSeconds());
        if (task == null || !task.token().equals(token) || !session.remove(pending, task) || shop == null
                || !market.authorized(player, shop) || System.nanoTime() - task.started() > ttlNanos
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
                .clickEvent(ClickEvent.copyToClipboard(id)));
    }

    private CompletableFuture<Boolean> withdraw(Player player, ItemStack hand, int count,
                                                Function<Held, CompletableFuture<Boolean>> operation) {
        var shop = Objects.requireNonNull(market.plugin.active());
        var basket = new BasketSettlement(shop, player.getUniqueId());
        var stack = new StagedItem(UUID.randomUUID(), ShopItems.encodeBundle(hand, count));
        return basket.acquireOne(stack, () -> market.inventory(player, () -> {
            var inventory = player.getInventory();
            if (!market.authorized(player, shop) || !inventory.getItemInMainHand().equals(hand)) return false;
            inventory.setItemInMainHand(hand.getAmount() == count ? null : hand.asQuantity(hand.getAmount() - count));
            return true;
        })).thenCompose(held -> {
            if (held == null) return CompletableFuture.completedFuture(false);
            return CompletableFuture.completedFuture(held).thenCompose(operation)
                    .exceptionallyCompose(error -> basket.release(held).thenCompose(v -> CompletableFuture.failedFuture(error)));
        });
    }
}

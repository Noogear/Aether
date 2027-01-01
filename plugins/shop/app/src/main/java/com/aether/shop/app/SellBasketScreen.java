package com.aether.shop.app;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopItems;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import com.aether.shop.api.TradeBoard;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.app.BasketPlanner.Group;
import com.aether.shop.app.BasketSettlement.Held;
import com.aether.shop.app.BasketSettlement.StagedItem;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 确认前只保存选择快照，物品始终留在背包。确认后按商品合并打包并容错取走，单次触发事件并支持求购比价拆分。 */
final class SellBasketScreen {
    private final ItemStack[] selected = new ItemStack[MenuScreen.LOWER_CANVAS_SLOTS];
    private final ShopMarket market;
    private final ShopSettlement shop;
    private final Player viewer;
    private final BasketSettlement basket;
    private final ShopCatalog catalog;
    private final AetherShopPlugin.Location location;
    private final Consumer<Component> reply;
    private final long revision;
    private boolean settling;

    SellBasketScreen(ShopMarket market, ShopSettlement shop, Player player, AetherShopPlugin.Location location) {
        this.market = market;
        this.shop = shop;
        viewer = player;
        basket = new BasketSettlement(shop, player.getUniqueId());
        catalog = market.catalog.get();
        this.location = location;
        revision = market.items.epoch();
        reply = market.plugin.scheduler().replyTo(player);
    }

    boolean open(boolean autoSelect) {
        var screen = MenuScreen.create(MenuKind.CHEST_6, market.messages.render("basket-title"))
                .scheduler(market.plugin.scheduler()).clickThrottleMillis(150).onPlayerInventoryClick(this::select);
        var border = ItemFactory.of(Material.GRAY_STAINED_GLASS_PANE)
                .set(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(true).build()).build();
        for (int i = selected.length; i < screen.size(); i++) screen.slot(i, border, null);
        screen.slot(40, button(Material.BOOK, "basket-help", "basket-guide"), null);
        action(screen, 46, button(Material.COMPASS, "hub-back", "basket-back"), session -> market.open(viewer));
        action(screen, 47, button(Material.HOPPER, "basket-all", "basket-all-hint"), this::selectAll);
        action(screen, 49, summary(), this::submit);
        action(screen, 51, button(Material.BRUSH, "basket-clear", "basket-clear-hint"), this::clear);
        action(screen, 52, button(Material.BARRIER, "basket-close", "basket-back"), MenuSession::close);
        var session = screen.open(viewer);
        if (session == null) return false;
        market.display.play(viewer, Cue.OPEN);
        if (autoSelect) selectAll(session);
        return true;
    }

    private void action(MenuScreen screen, int slot, ItemStack icon, Consumer<MenuSession> task) {
        screen.slot(slot, icon, click -> {
            if (!settling && click.action() == MenuClick.Action.LEFT) task.accept(click.session());
        });
    }

    private ItemStack button(Material material, String title, String hint) {
        return ItemFactory.of(material).name(MessageBundle.localized(viewer, market.messages.render(title)))
                .lore(MessageBundle.localized(viewer, market.messages.render(hint))).build();
    }

    private ItemStack summary() {
        boolean any = false;
        for (var item : selected) {
            if (item != null) {
                any = true;
                break;
            }
        }
        var icon = ItemFactory.of(any ? Material.EMERALD : Material.GRAY_DYE);
        var title = market.messages.render(any ? "basket-confirm" : "basket-empty");
        var item = icon.name(MessageBundle.localized(viewer, title))
                .set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, any).build();
        ShopViewItems.appendLore(viewer, item, BasketPlanner.summaryLore(market, shop, catalog, viewer, selected));
        return item;
    }

    private void changed(MenuSession session) {
        session.updateSlot(49, summary());
        market.display.play(viewer, Cue.SELECT);
    }

    private void clear(MenuSession session) {
        reset(session);
        changed(session);
    }

    private void reset(MenuSession session) {
        for (int i = 0; i < selected.length; i++) {
            if (selected[i] != null) session.clearSlotWithHandler(display(i));
            selected[i] = null;
        }
    }

    private void selectAll(MenuSession session) {
        if (!valid()) {
            session.close();
            reply.accept(market.messages.render("expired"));
            return;
        }
        reset(session);
        boolean found = false;
        for (int i = 0; i < selected.length; i++) {
            var item = viewer.getInventory().getItem(i);
            if (item == null || item.isEmpty()) continue;
            var key = market.matchSellable(viewer, catalog, item);
            if (key == null) continue;
            int count = catalog.saleBatch(key, item.getAmount(), 0);
            if (count == 0) continue;
            put(session, i, key, item.asQuantity(count));
            found = true;
        }
        if (!found) reply.accept(market.messages.render("basket-no-items"));
        changed(session);
    }

    private static int display(int index) { return (index + 27) % MenuScreen.LOWER_CANVAS_SLOTS; }

    private void select(MenuClick click) {
        if (settling || click.session().isClosed()) return;
        int index = click.slot();
        var stack = viewer.getInventory().getItem(index);
        if (stack == null || stack.isEmpty()) return;
        if (click.action() != MenuClick.Action.LEFT && click.action() != MenuClick.Action.RIGHT) return;
        var key = market.matchSellable(viewer, catalog, stack);
        if (key == null) {
            reply.accept(market.messages.render("basket-unmatched"));
            return;
        }
        add(click, key, index, stack);
    }

    private void add(MenuClick click, String key, int index, ItemStack stack) {
        var old = selected[index];
        int count = old != null && old.isSimilar(stack) ? old.getAmount() : 0;
        int amount = catalog.saleBatch(key, stack.getAmount(), click.action() == MenuClick.Action.LEFT ? 0 : count + 1);
        if (amount == 0 || amount == count) {
            reply.accept(market.messages.render(count == 0 ? "basket-incomplete" : "basket-limit"));
            return;
        }
        put(click.session(), index, key, stack.asQuantity(amount));
        changed(click.session());
    }

    private void put(MenuSession session, int index, String key, ItemStack selection) {
        selected[index] = selection;
        int display = display(index);
        var preview = selection.clone();
        ShopViewItems.appendLore(viewer, preview, List.of(market.messages.render("basket-selected", selection.getAmount()),
                market.messages.render("basket-remove")));
        session.setSlot(display, preview, click -> {
            if (settling) return;
            if (click.action() != MenuClick.Action.LEFT && click.action() != MenuClick.Action.RIGHT) return;
            int next = click.action() == MenuClick.Action.RIGHT
                    ? catalog.saleBatch(key, selection.getAmount() - 1, 0) : 0;
            if (next > 0) put(session, index, key, selection.asQuantity(next));
            else {
                selected[index] = null;
                session.clearSlotWithHandler(display);
            }
            changed(session);
        });
    }

    private boolean valid() {
        return market.authorized(viewer, shop) && market.catalog.get() == catalog && market.items.epoch() == revision
                && location.equals(market.plugin.location(viewer));
    }

    private void submit(MenuSession session) {
        if (settling || session.isClosed()) return;
        if (!valid()) {
            session.close();
            reply.accept(market.messages.render("expired"));
            return;
        }
        var plan = BasketPlanner.consolidate(market, catalog, viewer, location, selected);
        int totalSlots = 0;
        for (var item : selected) if (item != null) totalSlots++;
        if (plan.skippedSlots() > 0) reply.accept(market.messages.render("basket-skipped", plan.skippedSlots()));
        if (plan.groups().isEmpty()) {
            if (totalSlots == 0) reply.accept(market.messages.render("basket-guide"));
            return;
        }
        settleSelection(session, plan.groups(), totalSlots);
    }

    private void settleSelection(MenuSession session, List<Group> groups, int totalSelectedSlots) {
        settling = true;
        var staged = groups.stream().map(Group::stack).toList();
        basket.acquirePartial(staged, () -> drain(session, groups))
                .thenCompose(tickets -> settle(groups, tickets))
                .whenComplete((soldSlots, failure) -> {
                    if (failure != null) reply.accept(market.failure(failure));
                    else {
                        boolean complete = soldSlots == totalSelectedSlots;
                        reply.accept(market.inbox(complete ? "basket-result" : "basket-partial", soldSlots, totalSelectedSlots));
                        market.display.play(viewer, complete ? Cue.SUCCESS : Cue.NOTICE);
                    }
                    market.plugin.scheduler().runOnEntity(viewer, () -> {
                        if (!session.isClosed()) session.close();
                    }, null);
                });
    }

    private CompletableFuture<BitSet> drain(MenuSession session, List<Group> groups) {
        var task = market.plugin.scheduler().supplyOnEntity(viewer, () -> {
            if (session.isClosed() || !valid()) return new BitSet();
            var taken = BasketPlanner.drainGroups(viewer, groups);
            if (!taken.isEmpty()) session.close();
            return taken;
        });
        return task.exceptionallyCompose(error -> task.isCancelled()
                ? completedFuture(new BitSet()) : CompletableFuture.failedFuture(error));
    }

    private CompletableFuture<Integer> settle(List<Group> groups, List<Held> tickets) {
        var byOp = new HashMap<UUID, Group>(groups.size());
        for (var group : groups) byOp.put(group.stack().operation(), group);
        var result = completedFuture(0);
        for (var held : tickets) {
            var group = Objects.requireNonNull(byOp.get(held.stack().operation()));
            result = result.thenCompose(count -> completedFuture(held).thenCompose(h -> sell(group, h))
                    .exceptionallyCompose(error -> {
                        reply.accept(market.failure(error));
                        return giveBack(held);
                    }).handle((sold, failure) -> {
                        if (failure != null) reply.accept(market.failure(failure));
                        return Boolean.TRUE.equals(sold) ? count + group.slots().size() : count;
                    }));
        }
        return result;
    }

    private CompletableFuture<Boolean> sell(Group group, Held held) {
        return shop.io().supply(() -> shop.journal().pool().readSnapshot(s ->
                CompositePoolQuoter.load(s, catalog, shop.ledger().currencies(), group.query())))
                .thenCompose(pricing -> evaluateAndRoute(held, group.sample(), pricing));
    }

    private record Match(ShopMarket.Preview preview, @Nullable Listing listing, @Nullable Group rest) {}

    /** 单次实体线程询价并派发一次 PreTradeEvent；仅在单币种且存在求购盘时异步比价并复用同一倍率。 */
    private CompletableFuture<Boolean> evaluateAndRoute(Held held, ItemStack sample, CompositePoolQuoter pricing) {
        return market.plugin.scheduler().supplyOnEntity(viewer, () -> {
            if (!valid()) throw new StaleOffer(pricing.query().key());
            var full = market.prepare(viewer, shop, pricing, location, sample.clone());
            if (!market.eligible(shop, viewer, full)) throw new StaleOffer(pricing.query().key());
            return full;
        }).thenCompose(full -> {
            var board = market.desk.orders();
            var amounts = full.order().quote().amounts();
            if (board == null || amounts.size() != 1) return official(held, full);
            var coin = amounts.keySet().iterator().next();
            return board.book().best(pricing.query().player(), ShopItems.encodeSample(sample), coin)
                    .thenCompose(listing -> listing == null ? official(held, full)
                            : market.plugin.scheduler().supplyOnEntity(viewer, () -> resolveMatch(sample, pricing, full, board, listing))
                                    .thenCompose(match -> match.listing() == null ? official(held, match.preview())
                                            : market.desk.submit(board, () -> matched(board, held, match))));
        });
    }

    private Match resolveMatch(ItemStack sample, CompositePoolQuoter pricing, ShopMarket.Preview full,
                               MarketOrders board, Listing listing) {
        var q = pricing.query();
        if (!valid()) throw new StaleOffer(q.key());
        var part = pricing.matchQuantity(ShopMarket.context(viewer::hasPermission, location), listing.position().remaining());
        if (part == null) return new Match(full, null, null);
        int count = part.query().count();
        boolean whole = count == q.count();
        var candidate = whole ? full : market.reprice(viewer, shop, part, location, sample.clone(), full.factorBps());
        if (!market.eligible(shop, viewer, candidate)) throw new StaleOffer(q.key());
        if (!prefer(board, listing, candidate.order())) return new Match(full, null, null);
        if (whole) return new Match(candidate, listing, null);
        int left = q.count() - count;
        var query = market.query(viewer, q.key(), Side.SELL, left, location);
        var rest = new Group(q.key(), sample, left, List.of(),
                new StagedItem(query.operation(), ShopItems.encodeBundle(sample, left)), query);
        return new Match(candidate, listing, rest);
    }

    private CompletableFuture<Boolean> matched(MarketOrders board, Held held, Match match) {
        var rest = match.rest();
        if (rest == null) return fill(board, held, match);
        var first = new StagedItem(held.stack().operation(), match.preview().order().bundlePayload());
        return basket.split(held, first, rest.stack()).thenCompose(parts ->
                fill(board, parts.getFirst(), match).thenCompose(ok -> ok ? sell(rest, parts.getLast())
                        : giveBack(parts.getLast())).exceptionallyCompose(error ->
                        basket.release(parts.getFirst()).thenCompose(v -> basket.release(parts.getLast()))
                                .thenCompose(v -> CompletableFuture.failedFuture(error))));
    }

    static boolean prefer(MarketOrders board, Listing listing, ShopIntent.Order order) {
        var q = order.quote();
        var coin = listing.terms().currency();
        if (q.amounts().size() != 1 || !q.amounts().containsKey(coin)) return false;
        long net = q.amounts().get(coin);
        if (order.policy() != null) {
            var ctx = new LedgerRoutingPolicy.Context(q.operation(), order.channel(), "AetherShop", "preview");
            net = order.policy().personalIncome(new LedgerRoutingPolicy.RoutingRequest(ctx, q.player(), q.player(),
                    order.island(), coin, net));
        }
        return board.rules() instanceof TradeBoard.BuyOrder buy && buy.prefer(listing, q.quantity(), net);
    }

    private CompletableFuture<Boolean> fill(MarketOrders board, Held held, Match match) {
        var order = match.preview().order();
        var q = order.quote();
        return market.inventory(viewer, () -> market.eligible(shop, viewer, match.preview())).thenCompose(ok ->
                ok ? board.fill(q.operation(), Objects.requireNonNull(match.listing()), q.player(), q.quantity(), held, order)
                        : giveBack(held));
    }

    private CompletableFuture<Boolean> official(Held held, ShopMarket.Preview preview) {
        return basket.sell(held, preview.order(), () -> market.inventory(viewer, () -> market.eligible(shop, viewer, preview)))
                .thenCompose(intent -> {
                    if (intent.ids().delivery() == null) return completedFuture(intent.phase() == ShopIntent.Phase.SETTLED);
                    return market.claim(shop, viewer, intent.ids().delivery()).thenApply(v -> false);
                });
    }

    private CompletableFuture<Boolean> giveBack(Held held) {
        return basket.release(held).thenCompose(released -> released
                ? market.claim(shop, viewer, held.ticket()).thenApply(v -> false) : completedFuture(false));
    }
}

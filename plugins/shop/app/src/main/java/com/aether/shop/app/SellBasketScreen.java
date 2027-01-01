package com.aether.shop.app;

import com.aether.shop.api.ShopItems;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.shop.api.ShopViewItems;
import com.aether.shop.api.TradeBoard.Listing;
import com.aether.shop.app.BasketSettlement.Held;
import com.aether.shop.app.BasketSettlement.StagedItem;
import com.aether.shop.app.CompositePoolQuoter.Query;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 确认前只保存选择快照，物品始终留在背包。确认并写入凭据后一次性取走所选数量。 */
final class SellBasketScreen {
    private final ItemStack[] selected = new ItemStack[MenuScreen.LOWER_CANVAS_SLOTS];
    private record Slot(int index, ItemStack item, StagedItem stack, Query query) {}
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

    boolean open() {
        var screen = MenuScreen.create(MenuKind.CHEST_6, market.messages.render("basket-title"))
                .scheduler(market.plugin.scheduler()).clickThrottleMillis(150).onPlayerInventoryClick(this::select);
        var border = ItemFactory.of(Material.GRAY_STAINED_GLASS_PANE)
                .set(DataComponentTypes.TOOLTIP_DISPLAY, io.papermc.paper.datacomponent.item.TooltipDisplay.tooltipDisplay()
                        .hideTooltip(true).build()).build();
        for (int i = selected.length; i < screen.size(); i++) screen.slot(i, border, null);
        screen.slot(40, button(Material.BOOK, "basket-help", "basket-guide"), null);
        action(screen, 46, button(Material.COMPASS, "hub-back", "basket-back"), session -> market.open(viewer));
        action(screen, 47, button(Material.HOPPER, "basket-all", "basket-all-hint"), this::selectAll);
        action(screen, 49, summary(), this::submit);
        action(screen, 51, button(Material.BRUSH, "basket-clear", "basket-clear-hint"), this::clear);
        action(screen, 52, button(Material.BARRIER, "basket-close", "basket-back"), MenuSession::close);
        boolean shown = screen.open(viewer) != null;
        if (shown) market.display.play(viewer, Cue.OPEN);
        return shown;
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
        int stacks = 0;
        int count = 0;
        for (var item : selected) {
            if (item == null) continue;
            stacks++;
            count += item.getAmount();
        }
        var icon = ItemFactory.of(count == 0 ? Material.GRAY_DYE : Material.EMERALD);
        var title = market.messages.render(count == 0 ? "basket-empty" : "basket-confirm");
        var item = icon.name(MessageBundle.localized(viewer, title))
                .set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, count > 0).build();
        ShopViewItems.appendLore(viewer, item, List.of(market.messages.render("basket-summary", stacks, count),
                market.messages.render("basket-pricing"), market.messages.render("basket-return")));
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
            var key = product(item);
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
        var key = product(stack);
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
        var slots = snapshot();
        int total = 0;
        for (var item : selected) if (item != null) total++;
        if (slots.size() < total) reply.accept(market.messages.render("basket-skipped", total - slots.size()));
        if (slots.isEmpty()) {
            if (total == 0) reply.accept(market.messages.render("basket-guide"));
            return;
        }
        settleSelection(session, slots, total);
    }

    private void settleSelection(MenuSession session, List<Slot> slots, int totalSelected) {
        settling = true;
        basket.acquire(slots.stream().map(Slot::stack).toList(),
                () -> market.inventory(viewer, () -> drain(session, slots)))
                .thenCompose(tickets -> settle(slots, tickets))
                .whenComplete((count, failure) -> {
                    if (failure != null) reply.accept(market.failure(failure));
                    else {
                        boolean complete = count == totalSelected;
                        reply.accept(market.inbox(complete ? "basket-result" : "basket-partial", count, totalSelected));
                        market.display.play(viewer, complete ? Cue.SUCCESS : Cue.NOTICE);
                    }
                    market.plugin.scheduler().runOnEntity(viewer, () -> {
                        if (!session.isClosed()) session.close();
                    }, null);
                });
    }

    private @Nullable String product(ItemStack item) {
        String custom = market.items.identify(item);
        String key = catalog.sellByItem().get(custom == null ? item.getType().name() : custom);
        if (key == null || catalog.plans().get(key).stream().noneMatch(com.aether.shop.domain.RecipeGraphEngine.Plan::safeSell)) return null;
        var product = catalog.products().get(key);
        if (!product.visible(System.currentTimeMillis())) return null;
        return ItemMatcher.exact(market.build(product, viewer)).matches(item) ? key : null;
    }

    private List<Slot> snapshot() {
        var slots = new ArrayList<Slot>();
        for (int i = 0; i < selected.length; i++) {
            var item = selected[i];
            if (item == null) continue;
            String key = product(item);
            if (key == null || !catalog.sellable(key, item.getAmount())) continue;
            var query = market.query(viewer, key, Side.SELL, item.getAmount(), location);
            var stack = new StagedItem(query.operation(), ShopItems.encode(item));
            slots.add(new Slot(i, item, stack, query));
        }
        return slots;
    }

    private boolean drain(MenuSession session, List<Slot> slots) {
        if (session.isClosed() || !valid()) return false;
        var inventory = viewer.getInventory();
        for (var slot : slots) {
            var item = inventory.getItem(slot.index());
            if (item == null || item.getAmount() < slot.item().getAmount() || !item.isSimilar(slot.item())) return false;
        }
        for (var slot : slots) {
            var stack = java.util.Objects.requireNonNull(inventory.getItem(slot.index()));
            int left = stack.getAmount() - slot.item().getAmount();
            inventory.setItem(slot.index(), left == 0 ? null : stack.asQuantity(left));
        }
        session.close();
        return true;
    }

    private CompletableFuture<Integer> settle(List<Slot> slots, List<Held> tickets) {
        var result = completedFuture(0);
        for (int i = 0; i < tickets.size(); i++) {
            var held = tickets.get(i);
            var slot = slots.get(i);
            result = result.thenCompose(count -> completedFuture(held).thenCompose(h -> sell(slot, h))
                    .exceptionallyCompose(error -> {
                        reply.accept(market.failure(error));
                        return giveBack(held);
                    }).handle((sold, failure) -> {
                        if (failure != null) reply.accept(market.failure(failure));
                        return Boolean.TRUE.equals(sold) ? count + 1 : count;
                    }));
        }
        return result;
    }

    private CompletableFuture<Boolean> sell(Slot slot, Held held) {
        var request = slot.query();
        return shop.io().supply(() -> shop.journal().pool().readSnapshot(s ->
                CompositePoolQuoter.load(s, catalog, shop.ledger().currencies(), request)))
                .thenCompose(pricing -> choose(held, slot.item(), pricing));
    }

    private CompletableFuture<Boolean> choose(Held held, ItemStack item, CompositePoolQuoter pricing) {
        var board = market.desk.orders();
        if (board == null) return quote(held, item, pricing, null, null);
        return market.plugin.scheduler().supplyOnEntity(viewer, () -> {
            if (!valid()) throw new StaleOffer(pricing.query().key());
            var amounts = pricing.select(ShopMarket.context(viewer::hasPermission, location)).quote().amounts();
            if (amounts.size() != 1) return CompletableFuture.<Listing>completedFuture(null);
            return board.book().best(pricing.query().player(), ShopItems.encode(item.asOne()), amounts.keySet().iterator().next());
        }).thenCompose(result -> result).thenCompose(row -> quote(held, item, pricing, board, row));
    }

    private record Match(ShopMarket.Preview preview, @Nullable Listing listing, @Nullable Slot rest) {}

    private CompletableFuture<Boolean> quote(Held held, ItemStack item, CompositePoolQuoter pricing,
                                             @Nullable MarketOrders board, @Nullable Listing listing) {
        return market.plugin.scheduler().supplyOnEntity(viewer, () -> prepare(item, held, pricing, board, listing))
                .thenCompose(match -> {
                    if (match.listing() == null) return official(held, match.preview());
                    return market.desk.submit(java.util.Objects.requireNonNull(board), () -> matched(board, held, match));
                });
    }

    private CompletableFuture<Boolean> matched(MarketOrders board, Held held, Match match) {
        var rest = match.rest();
        if (rest == null) return fill(board, held, match);
        var first = new StagedItem(held.stack().operation(), match.preview().order().payload());
        return basket.split(held, first, rest.stack()).thenCompose(parts ->
                fill(board, parts.getFirst(), match).thenCompose(ok -> ok ? sell(rest, parts.getLast())
                        : giveBack(parts.getLast())).exceptionallyCompose(error ->
                        basket.release(parts.getFirst()).thenCompose(v -> basket.release(parts.getLast()))
                                .thenCompose(v -> CompletableFuture.failedFuture(error))));
    }

    private Match prepare(ItemStack item, Held held, CompositePoolQuoter pricing, @Nullable MarketOrders board,
                          @Nullable Listing listing) {
        var q = pricing.query();
        if (!valid()) throw new StaleOffer(q.key());
        if (listing != null && board != null) {
            var part = pricing.matchQuantity(ShopMarket.context(viewer::hasPermission, location), listing.position().remaining());
            if (part != null) {
                int count = part.query().count();
                boolean whole = count == q.count();
                var candidate = market.prepare(viewer, shop, part, location, item.asQuantity(count),
                        whole ? held.stack().payload() : null);
                if (!market.eligible(shop, viewer, candidate)) throw new StaleOffer(q.key());
                if (prefer(board, listing, candidate.order())) {
                    if (whole) return new Match(candidate, listing, null);
                    var remaining = item.asQuantity(q.count() - count);
                    var query = market.query(viewer, q.key(), Side.SELL, remaining.getAmount(), location);
                    var rest = new Slot(-1, remaining, new StagedItem(query.operation(), ShopItems.encode(remaining)), query);
                    return new Match(candidate, listing, rest);
                }
                if (whole) return new Match(candidate, null, null);
            }
        }
        var full = market.prepare(viewer, shop, pricing, location, item.clone(), held.stack().payload());
        return new Match(full, null, null);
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
        return board.rules() instanceof com.aether.shop.api.TradeBoard.BuyOrder buy && buy.prefer(listing, q.quantity(), net);
    }

    private CompletableFuture<Boolean> fill(MarketOrders board, Held held, Match match) {
        var order = match.preview().order();
        var q = order.quote();
        return market.inventory(viewer, () -> market.eligible(shop, viewer, match.preview())).thenCompose(ok ->
                ok ? board.fill(q.operation(), java.util.Objects.requireNonNull(match.listing()), q.player(), q.quantity(), held, order)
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

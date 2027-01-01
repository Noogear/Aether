package com.aether.shop.app;

import com.aether.engine.item.ItemMatcher;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopItems;
import com.aether.shop.app.BasketSettlement.StagedItem;
import com.aether.shop.app.CompositePoolQuoter.Query;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

/** 出售篮估算、可售槽扫描、同商品合并打包与容错精确扣物。 */
final class BasketPlanner {
    record Contribution(int index, int amount) {}
    record Group(String key, ItemStack sample, int total, List<Contribution> slots, StagedItem stack, Query query) {}
    record Plan(List<Group> groups, int skippedSlots) {}

    private BasketPlanner() {}

    /** 检查玩家背包内是否存在至少一个满足最小批量的可售物品。 */
    static boolean hasSellable(ShopMarket market, ShopCatalog catalog, Player viewer) {
        var inv = viewer.getInventory();
        for (int i = 0; i < MenuScreen.LOWER_CANVAS_SLOTS; i++) {
            var item = inv.getItem(i);
            if (item == null || item.isEmpty()) continue;
            var key = market.matchSellable(viewer, catalog, item);
            if (key != null && catalog.saleBatch(key, item.getAmount(), 0) > 0) return true;
        }
        return false;
    }

    static List<Component> summaryLore(ShopMarket market, ShopSettlement shop, ShopCatalog catalog, Player viewer,
                                       ItemStack[] selected) {
        int stacks = 0;
        int count = 0;
        var counts = new Object2IntLinkedOpenHashMap<String>();
        for (var item : selected) {
            if (item == null) continue;
            stacks++;
            count += item.getAmount();
            var key = market.matchSellable(viewer, catalog, item);
            if (key != null) counts.addTo(key, item.getAmount());
        }
        var lines = new ArrayList<Component>(4);
        lines.add(market.messages.render("basket-summary", stacks, count));
        if (!counts.isEmpty()) {
            var estimate = shop.journal().index().estimateSell(catalog, counts, shop.ledger().currencies(), market.display.online());
            if (!estimate.totals().isEmpty()) {
                var money = market.views.checkout.money(shop, estimate.totals());
                lines.add(market.messages.render(estimate.partial() ? "basket-estimate-partial" : "basket-estimate", money));
            }
        }
        lines.add(market.messages.render("basket-pricing"));
        lines.add(market.messages.render("basket-return"));
        return lines;
    }

    /** 将背包中同一商品合并为多组大批量，减少数据库与实体线程往返次数。 */
    static Plan consolidate(ShopMarket market, ShopCatalog catalog, Player viewer, AetherShopPlugin.Location location,
                            ItemStack[] selected) {
        var buckets = new LinkedHashMap<String, List<Contribution>>();
        var samples = new LinkedHashMap<String, ItemStack>();
        int skipped = 0;
        for (int i = 0; i < selected.length; i++) {
            var item = selected[i];
            if (item == null) continue;
            var key = market.matchSellable(viewer, catalog, item);
            if (key == null || !catalog.sellable(key, item.getAmount())) {
                skipped++;
                continue;
            }
            buckets.computeIfAbsent(key, _ -> new ArrayList<>()).add(new Contribution(i, item.getAmount()));
            samples.putIfAbsent(key, item.asOne());
        }
        var groups = new ArrayList<Group>(buckets.size());
        for (var entry : buckets.entrySet()) {
            String key = entry.getKey();
            var sample = samples.get(key);
            int maxQty = market.maxTradeQuantity(sample);
            pack(market, viewer, location, key, sample, maxQty, entry.getValue(), groups);
        }
        return new Plan(List.copyOf(groups), skipped);
    }

    private static void pack(ShopMarket market, Player viewer, AetherShopPlugin.Location location, String key,
                             ItemStack sample, int maxQty, List<Contribution> slots, List<Group> out) {
        var current = new ArrayList<Contribution>();
        int total = 0;
        for (var slot : slots) {
            if (total > 0 && total + slot.amount() > maxQty) {
                out.add(buildGroup(market, viewer, location, key, sample, total, current));
                current = new ArrayList<>();
                total = 0;
            }
            current.add(slot);
            total += slot.amount();
        }
        if (total > 0) out.add(buildGroup(market, viewer, location, key, sample, total, current));
    }

    private static Group buildGroup(ShopMarket market, Player viewer, AetherShopPlugin.Location location, String key,
                                    ItemStack sample, int total, List<Contribution> slots) {
        var query = market.query(viewer, key, Side.SELL, total, location);
        var payload = ShopItems.encodeBundle(sample, total);
        return new Group(key, sample, total, List.copyOf(slots), new StagedItem(query.operation(), payload), query);
    }

    /** 逐组原子精确核对与扣物：某一组内若有槽位变动，只跳过该组而不使其他未变动商品作废。 */
    static BitSet drainGroups(Player viewer, List<Group> groups) {
        var taken = new BitSet(groups.size());
        var inventory = viewer.getInventory();
        for (int g = 0; g < groups.size(); g++) {
            var group = groups.get(g);
            if (!slotsReady(inventory, group)) continue;
            for (var slot : group.slots()) {
                var stack = Objects.requireNonNull(inventory.getItem(slot.index()));
                int left = stack.getAmount() - slot.amount();
                inventory.setItem(slot.index(), left == 0 ? null : stack.asQuantity(left));
            }
            taken.set(g);
        }
        return taken;
    }

    private static boolean slotsReady(PlayerInventory inventory, Group group) {
        var matcher = ItemMatcher.exact(group.sample());
        for (var slot : group.slots()) {
            var item = inventory.getItem(slot.index());
            if (item == null || item.getAmount() < slot.amount() || !matcher.matches(item)) return false;
        }
        return true;
    }
}

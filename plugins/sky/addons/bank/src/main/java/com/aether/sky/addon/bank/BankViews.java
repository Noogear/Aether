package com.aether.sky.addon.bank;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Loads financial snapshots once and builds only the page visible on the viewer's entity thread. */
record BankViews(SkyService sky, AetherScheduler scheduler, ViewNavHub navigation, SkinService skins) {
    private static final DateTimeFormatter LOCAL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    void overview(Treasury active, Player player, Island island) {
        var actor = player.getUniqueId();
        var funds = active.balanceAsync(island.id());
        var wallet = active.wallet(actor);
        var vip = active.isVipAsync(island.owner());
        var net = reports().netSince(AccountId.island(island.id()), sky.currency(),
                System.currentTimeMillis() - 86_400_000L);
        var view = CompletableFuture.allOf(funds, wallet, vip, net).thenApply(ignored -> {
            long capacity = active.capacity(island, vip.resultNow());
            return Map.of("net", sky.formatMoney(net.resultNow()), "progress", progress(funds.resultNow(), capacity),
                    "balance", sky.formatMoney(funds.resultNow()), "capacity", sky.formatMoney(capacity),
                    "wallet", sky.formatMoney(wallet.resultNow()));
        });
        dispatch(player, view, args -> {
            if (!active.canView(island, actor)) return;
            var values = new java.util.HashMap<>(args);
            values.putAll(controls(island, actor, active.books.coop(island.id())));
            sky.views().open(player, "treasury", values);
        });
    }

    static Map<String, String> controls(Island island, UUID actor, boolean coop) {
        boolean owner = island.owner().equals(actor);
        return Map.of("bank_owner", Boolean.toString(owner), "bank_enable_coop", Boolean.toString(owner && !coop),
                "bank_disable_coop", Boolean.toString(owner && coop));
    }

    static String progress(long balance, long capacity) {
        int filled = capacity <= 0L ? 0 : (int) Math.clamp(10.0 * balance / capacity, 0, 10);
        return "█".repeat(filled) + "░".repeat(10 - filled);
    }

    private static EconomyReportService reports() {
        var service = AetherServiceHub.find(EconomyReportService.class);
        if (service == null) throw new SkyProblem("errors.economy");
        return service;
    }

    void history(Treasury active, Player p, Island island, BankStatement statement) {
        int page = statement.page();
        String prefix = "history " + statement.filter().name() + " ";
        var reports = reports();
        dispatch(p, reports.accountHistory(AccountId.island(island.id()), statement.query(p.getUniqueId()), page, 25), rows -> {
            if (!active.canView(island, p.getUniqueId())) return;
            List<Entry> items = new ArrayList<>();
            items.add(overviewButton(p));
            for (var filter : BankStatement.Filter.values()) {
                var icon = filter == statement.filter() ? Material.WRITABLE_BOOK : Material.BOOK;
                items.add(sky.views().button(icon, sky.text(p, filter.label), "",
                        () -> sky.commands().run(p, "bank", "history " + filter.name())));
            }
            if (page > 1) {
                items.add(sky.views().button(Material.ARROW, sky.text(p, "addons.prev"), "",
                        () -> sky.commands().run(p, "bank", prefix + (page - 1))));
            }
            for (var row : rows) {
                var meta = row.meta();
                String title = sky.text(p, "addons.entry", sky.formatMoney(row.deltaMinor(), row.currency()), sky.formatMoney(row.balanceAfterMinor(), row.currency()));
                String actor = meta.actorId() == null ? "-" : resolveName(meta.actorId());
                String lore = sky.text(p, "addons.entry-details", LOCAL_TS.format(Instant.ofEpochMilli(meta.timestampMs())),
                        actor, meta.channel().message(), meta.note());
                items.add(sky.views().button(Material.PAPER, title, lore,
                        () -> p.sendMessage(sky.message("transaction", meta.txId()))));
            }
            if (rows.size() == 25 && page < Integer.MAX_VALUE) {
                items.add(sky.views().button(Material.ARROW, sky.text(p, "addons.more"), "",
                        () -> sky.commands().run(p, "bank", prefix + (page + 1))));
            }
            sky.views().list(p, sky.text(p, "addons.history"),
                    () -> active.canView(island, p.getUniqueId()) ? items : List.of(), island.id());
        });
    }

    private Entry overviewButton(Player p) {
        return sky.views().button(Material.GOLD_BLOCK, sky.text(p, "addons.overview"), "", () -> sky.commands().run(p, "bank", ""));
    }

    void contributions(Treasury active, Player p, Island island) {
        UUID viewer = p.getUniqueId();
        var totals = active.books.loadContributionsAsync(island.id(), sky.requireMembers(island));
        dispatch(p, totals.thenApply(BankViews::ordered), rows -> {
            if (!active.canView(island, viewer)) return;
            sky.views().list(p, sky.text(p, "addons.contribute"), ViewDataSource.syncSliced((ctx, offset, limit) ->
                    active.canView(island, viewer)
                            ? ViewDataSource.mapPage(rows, offset, limit, () -> overviewButton(p),
                                    row -> memberContributionEntry(p, row))
                            : ViewDataSource.PageResult.EMPTY), island.id());
        });
    }

    static List<Object2LongMap.Entry<UUID>> ordered(Object2LongMap<UUID> totals) {
        var rows = new ArrayList<>(totals.object2LongEntrySet());
        rows.sort(Comparator.<Object2LongMap.Entry<UUID>>comparingLong(Object2LongMap.Entry::getLongValue)
                .reversed().thenComparing(Object2LongMap.Entry::getKey));
        return rows;
    }

    private Entry memberContributionEntry(Player p, Object2LongMap.Entry<UUID> row) {
        UUID member = row.getKey();
        String name = resolveName(member);
        var line = sky.message("addons.net", sky.formatMoney(row.getLongValue()));
        var head = ItemFactory.of(Material.PLAYER_HEAD)
                .name(Component.text(name))
                .lore(Component.text(MessageBundle.plain(p, line)))
                .build();
        skins.resolveSync(new SkinSource.PlayerId(member, name), null).ifPresent(s -> s.applyTo(head));
        return Entry.extension(head, click -> p.sendMessage(line));
    }

    private String resolveName(UUID id) {
        String name = sky.playerName(id);
        return name != null && !name.isBlank() ? name : id.toString().substring(0, 8);
    }

    <T> void dispatch(Player p, CompletableFuture<T> data, Consumer<T> show) {
        navigation.openAfter(p, scheduler, data, show).exceptionally(failure -> {
            sky.commands().done(p, CompletableFuture.failedFuture(failure));
            return null;
        });
    }
}

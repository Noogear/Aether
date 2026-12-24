package com.aether.sky.addon.bank;

import com.aether.core.config.YamlLoader;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Hosts treasury controls and the server-wide island routing policy. */
public final class BankPlugin extends AetherPlugin {
    private enum Action { DEPOSIT, WITHDRAW, DIVIDE, WEIGHTED }
    private SkyService sky;
    private Treasury bank;
    private BackgroundIoExecutor lane;
    private long lastDay = Long.MIN_VALUE;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null || ledger.routingPolicy() != null) {
            getSLF4JLogger().warn("Treasury inactive: ledger unavailable or already routed");
            return;
        }
        var path = getDataPath().resolve("config.yml");
        if (!Files.isRegularFile(path)) saveResource("config.yml", false);
        var config = YamlLoader.loadFile(path);
        var scope = ctx.scope();
        lane = io(BackgroundIoExecutor.IoDomain.DATABASE);
        var books = scope.own(new BankBooks(this, sky, config));
        scope.own(sky.initialize("sky_bank", books::load));
        bank = new Treasury(this, sky, ledger, books, config);
        sky.memberPermission("sky_bank:funds", "", false);
        for (String flag : List.of("withdraw", "spend", "deposit")) {
            sky.memberPermission("sky_bank:" + flag, "sky_bank:funds", flag.equals("deposit"));
        }
        ledger.setRoutingPolicy(bank);
        scope.onClose(() -> {
            if (ledger.routingPolicy() == bank) ledger.setRoutingPolicy(null);
        });
        publishService(IslandBankService.class, bank);
        scope.own(sky.commands().player("bank", this::command));
        scope.own(sky.views().register(this, "treasury"));
        scope.own(sky.views().register(this, "dividends"));
        scope.own(sky.views().extension(this, "sky_bank:bank", Material.GOLD_BLOCK, "addons.bank", "bank"));
        registerListener(new Patrons());
        scope.own(get(PermissionService.class).onUserChanged(this::patron));
        scheduler().runAsyncRepeating(60000, 3600000, this::daily);
    }

    private final class Patrons implements Listener {
        @EventHandler public void join(PlayerJoinEvent event) { patron(event.getPlayer().getUniqueId()); }
    }

    private void patron(UUID player) {
        get(PermissionService.class).hasPermissionAsync(player, "aethersky.bank.vip").thenAccept(allowed -> {
            if (allowed) bank.patrons.add(player);
            else bank.patrons.remove(player);
        });
    }

    private synchronized void daily() {
        if (!sky.ready()) return;
        long today = LocalDate.now(ZoneOffset.UTC).toEpochDay();
        if (today == lastDay) return;
        boolean complete = true;
        for (Island island : sky.islands()) {
            try {
                bank.settle(island, today);
            } catch (RuntimeException error) {
                complete = false;
                getSLF4JLogger().error("Daily settlement for {}", island.id(), error);
            }
        }
        if (complete) lastDay = today;
    }

    private void command(Player player, String args) {
        var island = sky.require(player, "");
        var parts = args.split(" ");
        switch (parts[0]) {
            case "" -> overview(player, island);
            case "history" -> history(player, island, parts.length > 1 ? Integer.parseInt(parts[1]) : 1);
            case "share" -> contributions(player, island);
            case "payout" -> sky.views().open(player, "dividends", Map.of());
            default -> transaction(player, island, args, parts);
        }
    }

    private void overview(Player player, Island island) {
        var actor = player.getUniqueId();
        var view = lane.supply(() -> Map.of("balance", Long.toString(bank.funds(island.id())),
                "capacity", Long.toString(bank.capacity(island)), "wallet", Long.toString(bank.wallet(actor))));
        dispatch(player, view.thenCompose(args -> scheduler().supplyOnEntity(player, () -> {
            if (island.equals(sky.member(actor))) sky.views().open(player, "treasury", args);
            return true;
        })));
    }

    private void transaction(Player p, Island island, String args, String[] parts) {
        if (parts.length < 2) throw new SkyProblem("addons.amount");
        var actor = p.getUniqueId();
        var op = Action.valueOf(parts[0].toUpperCase(java.util.Locale.ROOT));
        if (parts[1].equals("half")) {
            var base = lane.supply(() -> op == Action.DEPOSIT ? bank.wallet(actor) : bank.funds(island.id()));
            dispatch(p, base.thenCompose(total -> scheduler().supplyOnEntity(p, () -> {
                sky.commands().run(p, "bank", parts[0] + " " + total / 2);
                return true;
            })));
            return;
        }
        long amount = Long.parseLong(parts[1]);
        if (amount <= 0) throw new SkyProblem("addons.amount");
        String title = sky.text(p, "addons.money", sky.text(p, "addons." + parts[0]), amount);
        if (!sky.commands().confirm(p, "bank " + parts[0] + " " + amount, args, title)) return;
        String permission = op == Action.DEPOSIT ? "sky_bank:deposit" : "sky_bank:withdraw";
        sky.commands().done(p, sky.exclusive(island, actor, permission, () -> lane.run(() -> {
            switch (op) {
                case DEPOSIT, WITHDRAW -> bank.transfer(island, actor, amount, op == Action.DEPOSIT);
                case DIVIDE, WEIGHTED -> bank.dividends(island, actor, amount, op == Action.WEIGHTED);
            }
        })));
    }

    private void history(Player p, Island island, int page) {
        var reports = AetherServiceHub.require(EconomyReportService.class);
        var query = reports.accountHistory(AccountId.island(island.id()), Math.max(1, page), 25);
        dispatch(p, query.thenCompose(rows -> scheduler().supplyOnEntity(p, () -> {
            if (!island.equals(sky.member(p.getUniqueId()))) return false;
            List<Entry> items = new ArrayList<>();
            items.add(overviewButton(p));
            for (var row : rows) {
                var title = sky.text(p, "addons.entry", row.deltaMinor(), row.balanceAfterMinor());
                String time = Instant.ofEpochMilli(row.meta().timestampMs()).toString();
                items.add(sky.views().button(Material.PAPER, title, time, () -> p.sendMessage(sky.text(p, "transaction", row.meta().txId()))));
            }
            if (rows.size() == 25) items.add(sky.views().button(Material.ARROW, sky.text(p, "addons.more"), "",
                    () -> sky.commands().run(p, "bank", "history " + (page + 1))));
            sky.views().list(p, sky.text(p, "addons.history"), items);
            return true;
        })));
    }

    private Entry overviewButton(Player p) {
        return sky.views().button(Material.GOLD_BLOCK, sky.text(p, "addons.overview"), "", () -> sky.commands().run(p, "bank", ""));
    }

    private void contributions(Player p, Island island) {
        List<Entry> items = new ArrayList<>();
        items.add(overviewButton(p));
        if (island.owner().equals(p.getUniqueId())) items.add(sky.views().button(Material.DIAMOND,
                sky.text(p, "addons.contribute"), "", () -> sky.commands().run(p, "bank", "payout")));
        for (UUID member : sky.members(island.id())) {
            long net = bank.books.get(island.id(), member).contribution();
            items.add(sky.views().button(Material.PLAYER_HEAD, sky.text(p, "addons.net", net), sky.text(p, "playerid", member),
                    () -> p.sendMessage(sky.text(p, "playerid", member))));
        }
        sky.views().list(p, sky.text(p, "addons.contribute"), items);
    }

    private void dispatch(Player p, CompletableFuture<?> future) {
        future.exceptionally(failure -> {
            sky.commands().done(p, CompletableFuture.failedFuture(failure));
            return null;
        });
    }
}

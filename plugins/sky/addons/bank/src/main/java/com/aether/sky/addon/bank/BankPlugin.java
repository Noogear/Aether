package com.aether.sky.addon.bank;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlSync;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Hosts treasury controls, daily settlement, and the island economy routing policy. */
public final class BankPlugin extends AetherPlugin {
    private enum Action { DEPOSIT, WITHDRAW, DIVIDE, WEIGHTED }
    private static final DateTimeFormatter LOCAL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    private SkyService sky;
    private ConfigHandle<BankConfig> configHandle;
    private volatile @Nullable BankBooks books;
    private volatile @Nullable Treasury bank;
    private final AtomicBoolean settling = new AtomicBoolean();
    private BackgroundIoExecutor lane;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        configHandle = ConfigHandle.ofCodec("sky-bank", getDataPath().resolve("config.yml"), BankConfig.CODEC)
                .defaultResource(() -> getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .interpolator(ConfigInterpolator.ENV)
                .build();
        ctx.registerReloadable(configHandle);
        var scope = ctx.scope();
        scope.own(sky.registerReloadable(configHandle));
        registerListener(new LifecycleListener());
        lane = io(BackgroundIoExecutor.IoDomain.DATABASE);
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", db -> attachDatabase(ctx, db)));
        sky.memberPermission("sky_bank:funds", "", false);
        for (String flag : List.of("withdraw", "spend", "deposit")) {
            sky.memberPermission("sky_bank:" + flag, "sky_bank:funds", "deposit".equals(flag));
        }
        scope.own(sky.commands().player("bank", this::command));
        sky.views().register(this, scope, "treasury", "dividends");
        scope.own(sky.views().extension(this, "sky_bank:bank", Material.GOLD_BLOCK, "addons.bank", "bank"));
        scope.own(scheduler().runAsyncRepeating(60_000, 3_600_000, this::daily));
    }

    private CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        return lane.run(() -> {
            var scope = ctx.scope();
            BankBooks created = BankBooks.create(this, sky, scope, db, () -> configHandle.get().daily());
            books = created;
            scope.onClose(() -> books = null);
            var hub = java.util.Objects.requireNonNull(AetherServiceHub.shared());
            scope.own(hub.rootContainer().watchService(EconomyLedgerService.class, ledger -> attachEconomy(hub, scope, created, ledger)));
        });
    }

    private final class LifecycleListener implements Listener {
        @EventHandler
        public void onChanged(SkyEvents.Changed event) {
            var kind = event.kind();
            if (kind != SkyEvents.Changed.Kind.PURGE && kind != SkyEvents.Changed.Kind.DELETE) return;
            BankBooks loaded = books;
            if (loaded != null) loaded.evictIslandCold(event.island().id());
        }
    }

    private Registration attachEconomy(AetherServiceHub hub, ResourceScope scope, BankBooks loaded, EconomyLedgerService ledger) {
        var permissions = get(PermissionService.class);
        Treasury created = new Treasury(lane, sky, ledger,
                owner -> permissions.hasPermissionAsync(owner, "aethersky.bank.vip"), loaded, configHandle);
        var routing = ledger.registerRoutingPolicy(created);
        try {
            var service = hub.rootContainer().registerScoped(IslandBankService.class, created, scope);
            var ready = sky.onReady(() -> loaded.postings.recover(loaded, ledger, null).whenComplete((v, failure) -> {
                if (failure != null) {
                    getSLF4JLogger().error("Bank recovery failed, treasury remains closed", failure);
                } else if (AetherServiceHub.find(IslandBankService.class) == created) {
                    created.ready = true;
                    bank = created;
                }
            }));
            return () -> {
                ready.close();
                created.ready = false;
                bank = null;
                routing.close();
                service.close();
            };
        } catch (RuntimeException | Error failure) {
            routing.close();
            throw failure;
        }
    }

    private void daily() {
        Treasury active = bank;
        if (active == null || !sky.ready()) return;
        long today = MoneyMath128.utcEpochDay(System.currentTimeMillis());
        if (today <= active.books.lastSettledDay() || !settling.compareAndSet(false, true)) return;
        List<Island> all = List.copyOf(sky.islands());
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < all.size(); i += 16) {
            List<Island> wave = all.subList(i, Math.min(all.size(), i + 16));
            chain = chain.thenCompose(v -> {
                CompletableFuture<?>[] tasks = new CompletableFuture<?>[wave.size()];
                for (int j = 0; j < wave.size(); j++) {
                    Island island = wave.get(j);
                    tasks[j] = settleOne(active, island, today);
                }
                return CompletableFuture.allOf(tasks);
            });
        }
        chain.thenCompose(v -> active.flushSettlement())
                .thenCompose(v -> active.books.markSettledDay(today))
                .whenComplete((v, error) -> {
                    settling.set(false);
                    if (error != null) getSLF4JLogger().error("Daily settlement failed for day {}", today, error);
                });
    }

    private CompletableFuture<Void> settleOne(Treasury active, Island island, long today) {
        return lane.supply(() -> {
            long funds = active.balance(island.id());
            if (funds <= 0L) return CompletableFuture.<Void>completedFuture(null);
            if (!active.needsVipForSettle(island, funds)) {
                active.settle(island, today, funds, false);
                return CompletableFuture.<Void>completedFuture(null);
            }
            return active.isVipAsync(island.owner())
                    .thenAcceptAsync(vip -> active.settle(island, today, funds, vip), lane);
        }).thenCompose(stage -> stage);
    }

    private Treasury requireBank() {
        Treasury active = bank;
        if (active == null) throw new SkyProblem("errors.economy");
        return active;
    }

    private void command(Player player, String args) {
        Treasury active = requireBank();
        var island = sky.require(player, "");
        var parts = args.split(" +");
        switch (parts[0]) {
            case "" -> overview(active, player, island);
            case "history" -> history(player, island, parts.length > 1 ? parsePage(parts[1]) : 1);
            case "share" -> contributions(active, player, island);
            case "payout" -> {
                if (!island.owner().equals(player.getUniqueId())) throw new SkyProblem("errors.owner");
                sky.views().open(player, "dividends", Map.of());
            }
            default -> transaction(active, player, island, parts);
        }
    }

    private static int parsePage(String raw) {
        try {
            int page = Integer.parseInt(raw);
            if (page < 1) throw new SkyProblem("errors.invalid");
            return page;
        } catch (NumberFormatException ex) {
            throw new SkyProblem("errors.invalid");
        }
    }

    private void overview(Treasury active, Player player, Island island) {
        var actor = player.getUniqueId();
        var funds = active.balanceAsync(island.id());
        var wallet = active.wallet(actor);
        var vip = active.isVipAsync(island.owner());
        var view = CompletableFuture.allOf(funds, wallet, vip).thenApply(ignored -> Map.of(
                "balance", sky.formatMoney(funds.resultNow()),
                "capacity", sky.formatMoney(active.capacity(island, vip.resultNow())),
                "is_owner", String.valueOf(island.owner().equals(actor)),
                "wallet", sky.formatMoney(wallet.resultNow())
        ));
        dispatch(player, view, args -> {
            if (island.sameIsland(sky.member(actor))) sky.views().open(player, "treasury", args);
        });
    }

    private void transaction(Treasury active, Player p, Island island, String[] parts) {
        if (parts.length < 2) throw new SkyProblem("addons.amount");
        var actor = p.getUniqueId();
        var op = Action.valueOf(parts[0].toUpperCase(Locale.ROOT));
        if ((op == Action.DIVIDE || op == Action.WEIGHTED) && !island.owner().equals(actor)) {
            throw new SkyProblem("errors.owner");
        }
        String token = parts[1].toLowerCase(Locale.ROOT);
        if ("half".equals(token) || "all".equals(token)) {
            boolean all = "all".equals(token);
            var base = op == Action.DEPOSIT ? active.wallet(actor) : active.balanceAsync(island.id());
            dispatch(p, base, total -> {
                long amount = all ? total : total / 2L;
                if (amount <= 0L) throw new SkyProblem("addons.amount");
                confirmTx(active, p, island, op, amount);
            });
            return;
        }
        long amount = sky.parseMoney(parts[1]);
        if (amount <= 0L) throw new SkyProblem("addons.amount");
        confirmTx(active, p, island, op, amount);
    }

    private void confirmTx(Treasury active, Player p, Island island, Action op, long amount) {
        UUID actor = p.getUniqueId();
        String opKey = op.name().toLowerCase(Locale.ROOT);
        String title = sky.text(p, "addons.money", sky.text(p, "addons." + opKey), sky.formatMoney(amount));
        String permission = op == Action.DEPOSIT ? "sky_bank:deposit" : "sky_bank:withdraw";
        sky.commands().confirm(p, title, Component.text(sky.formatMoney(amount)), () ->
                sky.commands().done(p, sky.exclusive(island, actor, permission, () -> {
                    if (active != requireBank()) throw new SkyProblem("errors.stale");
                    var receipt = switch (op) {
                        case DEPOSIT, WITHDRAW -> active.transfer(island, actor, amount, op == Action.DEPOSIT);
                        case DIVIDE, WEIGHTED -> sky.membersAsync(island.id())
                                .thenApplyAsync(members -> active.dividends(island, actor, members, amount, op == Action.WEIGHTED), lane);
                    };
                    return receipt.thenCompose(active::confirm).thenRun(() -> {
                        if (op == Action.DEPOSIT && amount >= configHandle.get().notifyAbove()) {
                            sky.notifyPlayer(island.owner(), "addons.deposit-alert", sky.formatMoney(amount));
                        }
                    });
                })));
    }

    private void history(Player p, Island island, int page) {
        var reports = get(EconomyReportService.class);
        dispatch(p, reports.accountHistory(AccountId.island(island.id()), page, 25), rows -> {
            if (!island.sameIsland(sky.member(p.getUniqueId()))) return;
            List<Entry> items = new ArrayList<>();
            items.add(overviewButton(p));
            if (page > 1) {
                items.add(sky.views().button(Material.ARROW, sky.text(p, "addons.prev"), "",
                        () -> sky.commands().run(p, "bank", "history " + (page - 1))));
            }
            for (var row : rows) {
                var meta = row.meta();
                String title = sky.text(p, "addons.entry", sky.formatMoney(row.deltaMinor()), sky.formatMoney(row.balanceAfterMinor()));
                String actor = meta.actorId() == null ? "-" : resolveName(meta.actorId());
                String lore = sky.text(p, "addons.entry-details", LOCAL_TS.format(Instant.ofEpochMilli(meta.timestampMs())),
                        actor, meta.channel().message(), meta.note());
                items.add(sky.views().button(Material.PAPER, title, lore,
                        () -> p.sendMessage(sky.message("transaction", meta.txId()))));
            }
            if (rows.size() == 25) {
                items.add(sky.views().button(Material.ARROW, sky.text(p, "addons.more"), "",
                        () -> sky.commands().run(p, "bank", "history " + (page + 1))));
            }
            sky.views().list(p, sky.text(p, "addons.history"), items);
        });
    }

    private Entry overviewButton(Player p) {
        return sky.views().button(Material.GOLD_BLOCK, sky.text(p, "addons.overview"), "", () -> sky.commands().run(p, "bank", ""));
    }

    private void contributions(Treasury active, Player p, Island island) {
        UUID islandId = island.id();
        UUID viewerId = p.getUniqueId();
        sky.views().list(p, sky.text(p, "addons.contribute"), ViewDataSource.async((ctx, offset, limit) ->
                sky.membersAsync(islandId).thenCompose(members -> {
                    Island latest = sky.island(islandId);
                    if (active != bank || latest == null || !latest.sameIsland(sky.member(viewerId))) {
                        return CompletableFuture.completedFuture(ViewDataSource.PageResult.EMPTY);
                    }
                    return active.books.loadContributionsAsync(islandId, members)
                            .thenApply(totals -> buildContributionPage(p, latest, totals, offset, limit));
                })), islandId);
    }

    private ViewDataSource.PageResult buildContributionPage(
            Player p, Island island, Object2LongMap<UUID> totals, int offset, int limit
    ) {
        boolean isOwner = island.owner().equals(p.getUniqueId());
        List<Object2LongMap.Entry<UUID>> ordered = new ArrayList<>(totals.object2LongEntrySet());
        ordered.sort(Comparator.<Object2LongMap.Entry<UUID>>comparingLong(Object2LongMap.Entry::getLongValue)
                .reversed()
                .thenComparing(Object2LongMap.Entry::getKey));
        int prefix = isOwner ? 2 : 1;
        int total = prefix + ordered.size();
        int start = Math.min(total, offset);
        int size = Math.min(limit, total - start);
        List<Entry> items = new ArrayList<>(size);
        SkinService skins = get(SkinService.class);
        for (int i = 0; i < size; i++) {
            int idx = start + i;
            if (idx == 0) {
                items.add(overviewButton(p));
            } else if (isOwner && idx == 1) {
                items.add(sky.views().button(Material.DIAMOND, sky.text(p, "addons.contribute"), "",
                        () -> sky.commands().run(p, "bank", "payout")));
            } else {
                items.add(memberContributionEntry(p, skins, ordered.get(idx - prefix)));
            }
        }
        return new ViewDataSource.PageResult(items, total, total);
    }

    private Entry memberContributionEntry(Player p, SkinService skins, Object2LongMap.Entry<UUID> row) {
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

    private <T> void dispatch(Player p, CompletableFuture<T> data, Consumer<T> show) {
        get(ViewNavHub.class).openAfter(p, scheduler(), data, show).exceptionally(failure -> {
            sky.commands().done(p, CompletableFuture.failedFuture(failure));
            return null;
        });
    }
}

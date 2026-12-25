package com.aether.sky.addon.bank;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlSync;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Hosts treasury controls, daily settlement, and the island economy routing policy. */
public final class BankPlugin extends AetherPlugin {
    private enum Action { DEPOSIT, WITHDRAW, DIVIDE, WEIGHTED }
    private static final DateTimeFormatter LOCAL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    private SkyService sky;
    private ConfigHandle<BankBooks.BankConfig> configHandle;
    private volatile @Nullable BankBooks books;
    private volatile @Nullable Treasury bank;
    private final AtomicBoolean settling = new AtomicBoolean();
    private BackgroundIoExecutor lane;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        configHandle = ConfigHandle.ofCodec("sky-bank", getDataPath().resolve("config.yml"), BankBooks.BankConfig.CODEC)
                .defaultResource(() -> getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .interpolator(ConfigInterpolator.ENV)
                .build();
        ctx.registerReloadable(configHandle);
        var scope = ctx.scope();
        scope.own(sky.registerReloadable(configHandle));
        lane = io(BackgroundIoExecutor.IoDomain.DATABASE);
        registerListener(new PurgeListener());
        get(SessionRegistry.class).addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                Treasury active = bank;
                if (active != null) active.refreshVip(session.playerId());
            }
        }, scope);
        publishService(IslandBankService.class, new BankFacade());
        scope.own(SoftPluginBinder.bind(this, "AetherEconomy", this::attachEconomy, null));
        scope.own(get(SharedDatabaseRegistry.class).onPublish("aether-sky", db -> attachDatabase(ctx, db)));
        sky.memberPermission("sky_bank:funds", "", false);
        for (String flag : List.of("withdraw", "spend", "deposit")) {
            sky.memberPermission("sky_bank:" + flag, "sky_bank:funds", "deposit".equals(flag));
        }
        scope.own(sky.commands().player("bank", this::command));
        scope.own(sky.views().register(this, "treasury"));
        scope.own(sky.views().register(this, "dividends"));
        scope.own(sky.views().extension(this, "sky_bank:bank", Material.GOLD_BLOCK, "addons.bank", "bank"));
        scope.own(get(PermissionService.class).onUserChanged(id -> {
            Treasury active = bank;
            if (active != null) active.refreshVip(id);
        }));
        scheduler().runAsyncRepeating(60_000, 3_600_000, this::daily);
    }

    private void attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        lane.run(() -> {
            var scope = ctx.scope();
            BankBooks created = scope.own(BankBooks.create(this, sky, db, () -> configHandle.get().daily()));
            books = created;
            scope.own(db.registerTable("sky_bank_members", List.of(), created::load));
            scope.own(db.registerTable("sky_bank_state", List.of(), created::loadState));
            tryAttachEconomy();
        });
    }

    private Registration attachEconomy() {
        Treasury created = tryAttachEconomy();
        return () -> {
            if (created == null) return;
            var ledger = find(EconomyLedgerService.class);
            if (ledger != null && ledger.routingPolicy() == created) ledger.setRoutingPolicy(null);
            if (bank == created) bank = null;
        };
    }

    private @Nullable Treasury tryAttachEconomy() {
        BankBooks b = books;
        var ledger = find(EconomyLedgerService.class);
        if (b == null || ledger == null || bank != null || ledger.routingPolicy() != null) return bank;
        Treasury created = new Treasury(this, sky, ledger, get(PermissionService.class), b, configHandle);
        bank = created;
        ledger.setRoutingPolicy(created);
        return created;
    }

    private final class PurgeListener implements Listener {
        @EventHandler
        public void onChanged(SkyEvents.Changed event) {
            BankBooks b = books;
            if (b != null) b.onChange(event);
        }
    }

    private final class BankFacade implements IslandBankService {
        @Override public CurrencyId currency() { return sky.currency(); }
        @Override public long balance(UUID island) {
            Treasury active = bank;
            return active == null ? 0L : active.balance(island);
        }
        @Override public CompletableFuture<TransferResult> creditPrepaid(UUID tx, Island island, UUID visitor, long amount, int taxPpm) {
            Treasury active = bank;
            return active == null ? CompletableFuture.failedFuture(new SkyProblem("errors.economy"))
                    : active.creditPrepaid(tx, island, visitor, amount, taxPpm);
        }
        @Override public void expenseRefunded(UUID island, UUID actor, long amount, LocalDate chargedDayUtc) {
            Treasury active = bank;
            if (active != null) active.expenseRefunded(island, actor, amount, chargedDayUtc);
        }
        @Override public CompletableFuture<Integer> flushContributions() {
            BankBooks b = books;
            return b == null ? CompletableFuture.completedFuture(0) : b.flush();
        }
    }

    private void daily() {
        Treasury active = bank;
        BankBooks activeBooks = books;
        if (active == null || activeBooks == null || !sky.ready()) return;
        long today = MoneyMath128.utcEpochDay(System.currentTimeMillis());
        if (today <= activeBooks.lastSettledDay() || !settling.compareAndSet(false, true)) return;
        AtomicBoolean complete = new AtomicBoolean(true);
        List<Island> all = List.copyOf(sky.islands());
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < all.size(); i += 16) {
            List<Island> wave = all.subList(i, Math.min(all.size(), i + 16));
            chain = chain.thenCompose(v -> {
                CompletableFuture<?>[] tasks = new CompletableFuture<?>[wave.size()];
                for (int j = 0; j < wave.size(); j++) {
                    Island island = wave.get(j);
                    tasks[j] = settleOne(active, island, today).exceptionally(error -> {
                        complete.set(false);
                        getSLF4JLogger().error("Daily settlement failed for {}", island.id(), error);
                        return null;
                    });
                }
                return CompletableFuture.allOf(tasks);
            });
        }
        chain.whenComplete((v, ex) -> {
            settling.set(false);
            if (ex == null && complete.get()) activeBooks.markSettledDay(today);
        });
    }

    private CompletableFuture<Void> settleOne(Treasury active, Island island, long today) {
        return lane.supply(() -> active.funds(island.id())).thenCompose(funds -> {
            if (funds <= 0L) return CompletableFuture.completedFuture(null);
            if (!active.needsVipForSettle(island, funds)) {
                return lane.run(() -> active.settle(island, today, funds, false));
            }
            return active.isVipAsync(island.owner())
                    .thenAcceptAsync(vip -> active.settle(island, today, funds, vip), lane);
        });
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
        Registration guard = get(ViewNavHub.class).beginAsyncTransition(actor);
        var view = lane.supply(() -> Map.of(
                "balance", sky.formatMoney(active.funds(island.id())),
                "capacity", sky.formatMoney(active.capacity(island)),
                "wallet", sky.formatMoney(active.wallet(actor)),
                "is_owner", String.valueOf(island.owner().equals(actor))
        ));
        dispatch(player, guard, view.thenCompose(args -> scheduler().supplyOnEntity(player, () -> {
            if (island.sameIsland(sky.member(actor))) sky.views().open(player, "treasury", args);
            return true;
        })));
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
            Registration guard = get(ViewNavHub.class).beginAsyncTransition(actor);
            var base = lane.supply(() -> op == Action.DEPOSIT ? active.wallet(actor) : active.funds(island.id()));
            dispatch(p, guard, base.thenCompose(total -> scheduler().supplyOnEntity(p, () -> {
                long amount = all ? total : total / 2L;
                if (amount <= 0L) throw new SkyProblem("addons.amount");
                confirmTx(active, p, island, op, amount);
                return true;
            })));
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
        sky.commands().confirm(p, title, sky.formatMoney(amount), () ->
                sky.commands().done(p, sky.exclusive(island, actor, permission, () -> lane.run(() -> {
                    if (op == Action.DEPOSIT || op == Action.WITHDRAW) active.transfer(island, actor, amount, op == Action.DEPOSIT);
                    else active.dividends(island, actor, amount, op == Action.WEIGHTED);
                }))));
    }

    private void history(Player p, Island island, int page) {
        var reports = get(EconomyReportService.class);
        Registration guard = get(ViewNavHub.class).beginAsyncTransition(p.getUniqueId());
        dispatch(p, guard, reports.accountHistory(AccountId.island(island.id()), page, 25).thenCompose(rows ->
                scheduler().supplyOnEntity(p, () -> {
                    if (!island.sameIsland(sky.member(p.getUniqueId()))) return false;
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
                        String lore = LOCAL_TS.format(Instant.ofEpochMilli(meta.timestampMs()))
                                + " | " + actor + " | " + meta.channel().name() + " | " + meta.note();
                        items.add(sky.views().button(Material.PAPER, title, lore,
                                () -> p.sendMessage(sky.text(p, "transaction", meta.txId()))));
                    }
                    if (rows.size() == 25) {
                        items.add(sky.views().button(Material.ARROW, sky.text(p, "addons.more"), "",
                                () -> sky.commands().run(p, "bank", "history " + (page + 1))));
                    }
                    sky.views().list(p, sky.text(p, "addons.history"), items);
                    return true;
                })));
    }

    private Entry overviewButton(Player p) {
        return sky.views().button(Material.GOLD_BLOCK, sky.text(p, "addons.overview"), "", () -> sky.commands().run(p, "bank", ""));
    }

    private void contributions(Treasury active, Player p, Island island) {
        sky.views().list(p, sky.text(p, "addons.contribute"), () -> {
            List<Entry> items = new ArrayList<>();
            items.add(overviewButton(p));
            if (island.owner().equals(p.getUniqueId())) {
                items.add(sky.views().button(Material.DIAMOND, sky.text(p, "addons.contribute"), "",
                        () -> sky.commands().run(p, "bank", "payout")));
            }
            SkinService skins = get(SkinService.class);
            for (UUID member : sky.members(island.id())) {
                String name = resolveName(member);
                long net = active.books.get(island.id(), member).contribution();
                var head = ItemFactory.of(Material.PLAYER_HEAD)
                        .name(Component.text(name))
                        .lore(Component.text(sky.text(p, "addons.net", sky.formatMoney(net))))
                        .build();
                skins.resolveSync(new SkinSource.PlayerId(member, name), null).ifPresent(s -> s.applyTo(head));
                items.add(Entry.extension(head, click -> p.sendMessage(sky.text(p, "addons.net", sky.formatMoney(net)))));
            }
            return items;
        }, island.id());
    }

    private String resolveName(UUID id) {
        String name = sky.playerName(id);
        return name != null && !name.isBlank() ? name : id.toString().substring(0, 8);
    }

    private void dispatch(Player p, Registration guard, CompletableFuture<?> future) {
        future.whenComplete((v, failure) -> {
            guard.close();
            if (failure != null) sky.commands().done(p, CompletableFuture.failedFuture(failure));
        });
    }
}

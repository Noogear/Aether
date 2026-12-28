package com.aether.sky.addon.bank;

import com.aether.core.config.ConfigHandle;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.skin.SkinService;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Hosts treasury controls, daily settlement, and the island economy routing policy. */
public final class BankPlugin extends AetherPlugin {
    private enum Action { DEPOSIT, WITHDRAW, DIVIDE, WEIGHTED }
    private BankViews views;
    private SkyService sky;
    private ConfigHandle<BankConfig> configHandle;
    private volatile @Nullable BankBooks books;
    private volatile @Nullable Treasury bank;
    private BankRanking ranking;
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private BackgroundIoExecutor lane;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        configHandle = sky.registerConfig(this, ctx, "sky-bank", "config.yml", BankConfig.CODEC, null);
        var scope = ctx.scope();
        views = new BankViews(sky, scheduler(), get(ViewNavHub.class), get(SkinService.class));
        ranking = new BankRanking(sky, () -> bank);
        scope.own(sky.registerPlaceholders(ranking.placeholders()));
        registerListener(new LifecycleListener());
        lane = io(BackgroundIoExecutor.IoDomain.DATABASE);
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", db -> attachDatabase(ctx, db)));
        sky.islandPermission("sky_bank:funds", "", false, false);
        for (String flag : List.of("withdraw", "spend", "deposit")) {
            sky.islandPermission("sky_bank:" + flag, "sky_bank:funds", false, "deposit".equals(flag));
        }
        scope.own(sky.commands().player("bank", this::command, p -> List.of("top", "share", "payout", "deposit",
                "withdraw", "mode AUTO", "mode PERSONAL", "history ALL", "history INCOME", "history EXPENSE",
                "history MACHINE", "history MINE", "coop on", "coop off")));
        scope.own(sky.commands().admin("bank", this::admin, s -> List.of("info", "give", "take", "set")));
        sky.views().register(this, scope, "treasury", "dividends");
        scope.own(sky.views().extension(this, "sky_bank:bank", Material.GOLD_BLOCK, "addons.bank", "bank"));
        scope.own(scheduler().runAsyncRepeating(60_000, 60_000, this::refreshAccounts));
    }

    private CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        return lane.run(() -> {
            var scope = ctx.scope();
            BankBooks created = BankBooks.create(this, scope, db, () -> configHandle.get().daily());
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
            if (loaded == null) return;
            UUID id = event.island().id();
            loaded.evictIslandCold(id);
            if (kind == SkyEvents.Changed.Kind.PURGE && loaded.coop(id)) {
                loaded.coop(id, false).whenComplete((ignored, failure) -> {
                    if (failure != null) getSLF4JLogger().error("Could not retire bank access for {}", id, failure);
                });
            }
        }
    }

    private Registration attachEconomy(AetherServiceHub hub, ResourceScope scope, BankBooks loaded, EconomyLedgerService ledger) {
        var permissions = get(PermissionService.class);
        Treasury created = new Treasury(lane, sky, ledger,
                owner -> permissions.entitlementAsync(owner, "aethersky.bank.vip"), loaded, configHandle);
        var routing = ledger.registerRoutingPolicy(created);
        try {
            var service = hub.rootContainer().registerScoped(IslandBankService.class, created, scope);
            var ready = sky.onReady(() -> loaded.postings.recover(loaded, ledger, null).whenComplete((v, failure) -> {
                if (failure != null) {
                    getSLF4JLogger().error("Bank recovery failed, treasury remains closed", failure);
                } else if (AetherServiceHub.find(IslandBankService.class) == created) {
                    created.ready = true;
                    bank = created;
                    refreshAccounts();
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

    private void refreshAccounts() {
        Treasury active = bank;
        var reports = AetherServiceHub.find(EconomyReportService.class);
        if (active == null || reports == null || !sky.ready() || !refreshing.compareAndSet(false, true)) return;
        CompletableFuture.completedFuture(reports).thenCompose(r -> r.islandBalances(sky.currency()))
                .thenComposeAsync(rows -> {
                    if (active != bank || !sky.ready()) return CompletableFuture.completedFuture(null);
                    ranking.publish(rows);
                    return new BankSettlement(sky, lane, active, configHandle.get()).run(System.currentTimeMillis(), rows);
                }, lane).whenComplete((v, error) -> {
                    refreshing.set(false);
                    if (error != null) getSLF4JLogger().error("Treasury refresh or settlement failed", error);
                });
    }

    private void admin(CommandSender sender, String args) {
        String[] a = args.strip().split(" +");
        boolean read = a[0].equals("info");
        if (a.length != (read ? 2 : 3)) throw new SkyProblem("errors.invalid");
        var operation = read ? null : Treasury.Adjustment.parse(a[0]);
        long amount = read ? 0L : sky.parseMoney(a[2]);
        sky.resolvePlayerId(a[1]).thenAcceptAsync(target -> {
            if (!sender.hasPermission("aethersky.admin")) throw new SkyProblem("errors.command");
            Island island = sky.member(target);
            if (island == null) throw new SkyProblem("errors.unknown");
            if (operation == null) {
                showBalance(sender, island, requireBank().balanceAsync(island.id()));
                return;
            }
            var detail = sky.message("admin-confirm", island.displayName(), island.id(), a[0] + " " + sky.formatMoney(amount));
            sky.commands().confirmAdmin(sender, sky.commands().adminCommand("bank"), detail, user -> {
                UUID actor = user instanceof Player p ? p.getUniqueId() : null;
                showBalance(user, island, sky.exclusiveSystem(island, () -> requireBank().adjust(island, actor, operation, amount))
                        .thenApply(balance -> {
                            sky.audit().recordCustom(island.id(), actor, target, Key.key("sky_bank", a[0]), Long.toString(amount));
                            return balance;
                        }));
            });
        }, scheduler().senderThread(sender)).exceptionally(ex -> {
            sky.commands().done(sender, CompletableFuture.failedFuture(ex));
            return null;
        });
    }

    private void showBalance(CommandSender sender, Island island, CompletableFuture<Long> result) {
        var reply = scheduler().replyTo(sender);
        result.thenAccept(balance -> reply.accept(sky.message("addons.treasury-info", island.displayName(),
                sky.formatMoney(balance), requireBank().books.coop(island.id())))).exceptionally(ex -> {
                    sky.commands().done(sender, CompletableFuture.failedFuture(ex));
                    return null;
                });
    }

    private Treasury requireBank() {
        Treasury active = bank;
        if (active == null) throw new SkyProblem("errors.economy");
        return active;
    }

    private void command(Player player, String args) {
        Treasury active = requireBank();
        if ("top".equalsIgnoreCase(args)) {
            ranking.show(player);
            return;
        }
        var parts = args.split(" +");
        if (parts.length == 2 && "mode".equals(parts[0])) {
            sky.commands().done(player, active.setMode(player.getUniqueId(), parts[1]));
            return;
        }
        UUID actor = player.getUniqueId();
        var here = sky.currentIsland(actor);
        var island = here != null && active.books.coop(here.id()) && sky.trusted(here.id(), actor)
                ? here : sky.require(player, "");
        if (!active.canView(island, actor)) throw new SkyProblem("errors.access");
        if (parts[0].equals("coop")) {
            toggleCoop(player, island, actor, active, parts);
            return;
        }
        switch (parts[0]) {
            case "" -> views.overview(active, player, island);
            case "history" -> views.history(active, player, island, BankStatement.parse(parts));
            case "share" -> views.contributions(active, player, island);
            case "payout" -> {
                if (!island.owner().equals(player.getUniqueId())) throw new SkyProblem("errors.owner");
                sky.views().open(player, "dividends", Map.of());
            }
            default -> transaction(active, player, island, parts);
        }
    }

    private void toggleCoop(Player player, Island island, UUID actor, Treasury active, String[] parts) {
        if (parts.length != 2 || !island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        boolean value = switch (parts[1]) {
            case "on" -> true;
            case "off" -> false;
            default -> throw new SkyProblem("errors.invalid");
        };
        sky.commands().done(player, sky.exclusive(island, actor, "", () -> active.books.coop(island.id(), value)
                .thenRun(() -> sky.audit().recordCustom(island.id(), actor, null,
                        net.kyori.adventure.key.Key.key("sky_bank", "coop"), parts[1]))));
    }

    private void transaction(Treasury active, Player p, Island island, String[] parts) {
        if (parts.length != 2) throw new SkyProblem("addons.amount");
        var actor = p.getUniqueId();
        Action op;
        try {
            op = Action.valueOf(parts[0].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new SkyProblem("errors.invalid");
        }
        if ((op == Action.DIVIDE || op == Action.WEIGHTED) && !island.owner().equals(actor)) {
            throw new SkyProblem("errors.owner");
        }
        String token = parts[1].toLowerCase(Locale.ROOT);
        int divisor = switch (token) {
            case "quarter" -> 4;
            case "half" -> 2;
            case "all" -> 1;
            default -> 0;
        };
        if (divisor != 0) {
            var base = op == Action.DEPOSIT ? active.wallet(actor) : active.balanceAsync(island.id());
            views.dispatch(p, base, total -> {
                if (!active.canView(island, actor)) throw new SkyProblem("errors.stale");
                long amount = total / divisor;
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
        sky.commands().confirm(p, title, sky.message("addons.treasury-action", island.displayName(), sky.formatMoney(amount)), viewer ->
                sky.commands().done(viewer, sky.exclusiveSystem(island, () -> {
                    if (active != requireBank() || !active.canView(island, actor)) throw new SkyProblem("errors.stale");
                    var receipt = switch (op) {
                        case DEPOSIT, WITHDRAW -> active.transfer(island, actor, amount, op == Action.DEPOSIT);
                        case DIVIDE, WEIGHTED -> {
                            var members = sky.requireMembers(island);
                            yield lane.supply(() -> active.dividends(island, actor, members, amount, op == Action.WEIGHTED));
                        }
                    };
                    return receipt.thenCompose(active::confirm).thenRun(() -> {
                        if (op == Action.DEPOSIT && amount >= configHandle.get().notifyAbove()) {
                            sky.notifyPlayer(island.owner(), "addons.deposit-alert", sky.formatMoney(amount));
                        }
                    });
                })));
    }
}

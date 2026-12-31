package com.aether.sky.addon.oneblock.runtime;

import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.addon.oneblock.OneBlockPlugin;
import com.aether.sky.addon.oneblock.game.OneBlockActions;
import com.aether.sky.addon.oneblock.game.OneBlockCommand;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockRoutes;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.storage.OneBlockLedger;
import com.aether.sky.addon.oneblock.storage.OneBlockProgressStore;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Internal OneBlock class {@code OneBlockCommands}. */
public final class OneBlockCommands {
    private final OneBlockPlugin plugin;
    private final SkyService sky;
    private final MessageBundle messages;
    private final OneBlockEngine engine;
    private final OneBlockEncounters encounters;
    private final Supplier<@Nullable OneBlockProgressStore> database;

    public OneBlockCommands(OneBlockPlugin plugin, SkyService sky, MessageBundle messages, OneBlockEngine engine,
                     OneBlockEncounters encounters, Supplier<@Nullable OneBlockProgressStore> database) {
        this.plugin = plugin;
        this.sky = sky;
        this.messages = messages;
        this.engine = engine;
        this.encounters = encounters;
        this.database = database;
    }

    public List<String> suggestions(Player player) {
        var store = database.get();
        return store == null ? List.of() : store.rules(player.getUniqueId()).commands;
    }

    public void execute(Player player, String args) {
        var loc = player.getLocation();
        Island island = sky.at(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockZ());
        if (island == null || !sky.members(island.id()).contains(player.getUniqueId())) {
            messages.send(player, "oneblock.no-island");
            return;
        }
        OneBlockProgressStore store = database.get();
        OneBlockRun run = store == null ? null : store.acquire(island.id(), player.getUniqueId());
        if (run == null) {
            messages.send(player, "oneblock.busy");
            return;
        }
        Role role = OneBlockEngine.role(sky, player.getWorld());
        if (args.isBlank()) {
            status(player, store, run, role);
            return;
        }
        String[] parts = args.strip().toLowerCase(Locale.ROOT).split(" +");
        if (OneBlockCommand.BOARD.id.equals(parts[0])) {
            switchBoard(player, island, store, parts, role);
            return;
        }
        run.game.frame.role = role;
        var command = OneBlockCommand.find(parts[0]);
        if (command == null || !command.accessible(run.game, parts.length - 1)) {
            messages.send(player, "oneblock.invalid");
            return;
        }
        try {
            if (command.utility()) {
                utility(player, island, store, run, parts, role, command);
                return;
            }
            Choice choice = parse(run.game.rules, parts, role);
            if (choice == null) messages.send(player, "oneblock.invalid");
            else request(player, island, store, run, choice);
        } catch (NumberFormatException error) {
            messages.send(player, "oneblock.invalid");
        }
    }

    private void switchBoard(Player player, Island island, OneBlockProgressStore store, String[] parts, Role role) {
        UUID id = player.getUniqueId();
        if (parts.length == 1) {
            player.sendMessage(Component.text(store.rules(id).board + " / " + String.join(" · ", store.rules().boards.keySet())));
            return;
        }
        if (parts.length != 2 || role != Role.OVERWORLD || !store.select(id, parts[1])) {
            messages.send(player, "oneblock.invalid");
            return;
        }
        var next = store.acquire(island.id(), id);
        if (next == null) messages.send(player, "oneblock.busy");
        else {
            engine.refresh(player, island);
            status(player, store, next, role);
        }
    }

    private void utility(Player p, Island island, OneBlockProgressStore store, OneBlockRun run,
                         String[] parts, Role role, OneBlockCommand command) {
        switch (command) {
            case CATALOG -> {
                p.sendMessage(Component.text(sky.commands().command("ob", OneBlockCommand.USE.id + " …")));
                for (var line : OneBlockActions.catalog(run.game)) p.sendMessage(Component.text(line));
            }
            case MENU -> OneBlockMenus.open(sky, p, run.game, parts);
            case BOOKS -> books(p, run.game);
            case MARKET -> market(p, store, run.game, parts.length == 1 ? 0 : Long.parseLong(parts[1]));
            case HELP -> p.sendMessage(messages.render("oneblock.help", String.join(" · ", run.game.rules.commands)));
            case PREVIEW -> engine.forecast(p, island, run.anchor(role));
            case FRAME, UNFRAME -> socket(p, island, role, store, command == OneBlockCommand.UNFRAME);
            case RESUME -> {
                if (!encounters.resume(p, island, run)) messages.send(p, "oneblock.resume");
            }
            case ASSIST -> {
                run.assisting = !run.assisting;
                p.sendMessage(messages.render("oneblock.assist", run.assisting));
            }
            default -> throw new IllegalStateException(command.id);
        }
    }

    private void socket(Player p, Island island, Role role, OneBlockProgressStore store, boolean remove) {
        var plan = store.rules(p.getUniqueId());
        sky.exclusive(island, p.getUniqueId(), "", () -> plugin.scheduler().supplyOnEntity(p, () -> {
            var loc = p.getLocation();
            return island.sameIsland(sky.at(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockZ()))
                    && role == OneBlockEngine.role(sky, loc.getWorld())
                    && plan == store.rules(p.getUniqueId())
                    && OneBlockPortals.build(p, role, island, store.ledger.gate(island.id(), plan), plan, remove);
        })).whenComplete((ok, error) -> {
            if (error != null) failure(p, error);
            else if (ok) messages.send(p, "oneblock.success");
            else {
                var portal = plan.portal;
                p.sendMessage(messages.render("oneblock.socket", portal.islandRank, portal.required, portal.offsetX, portal.offsetZ));
            }
        });
    }

    public static @Nullable Choice parse(OneBlockPack pack, String[] parts, Role role) {
        return OneBlockCommand.choice(pack.entries, parts, role);
    }

    private boolean near(Player player, Island island, OneBlockGame j, Choice choice) {
        var card = j.rules.expeditions.find(choice);
        return card != null && encounters.near(player, island, j, card.world());
    }

    private static boolean isDungeon(OneBlockGame j, Choice c) {
        return c.action() == Action.CHALLENGE && j.rules.expeditions.dungeons.containsKey(c.id());
    }

    private static boolean isRealm(OneBlockGame j, Choice c) {
        return c.action() == Action.CHALLENGE && j.rules.expeditions.realms.containsKey(c.id());
    }

    private static long price(Choice choice) {
        return switch (choice.action()) {
            case BUY -> choice.amount();
            case CLAIM, PATH, COMPASS, COLLECT, CANCEL -> -1;
            default -> 0;
        };
    }

    private void request(Player player, Island island, OneBlockProgressStore store, OneBlockRun run, Choice choice) {
        if (choice.action() == Action.WITHDRAW && plugin.find(EconomyLedgerService.class) == null) {
            messages.send(player, "oneblock.unavailable");
            return;
        }
        if (isDungeon(run.game, choice) && !near(player, island, run.game, choice)) {
            messages.send(player, "oneblock.resume");
            return;
        }
        var quoted = store.rules(player.getUniqueId());
        if (!run.accepts(quoted, choice.action())) {
            messages.send(player, "oneblock.pending");
            return;
        }
        if (!OneBlockActions.allowed(run.game, choice) && !(choice.action() == Action.WITHDRAW && run.game.get(PAYOUT) != 0)) {
            messages.send(player, "oneblock.invalid");
            return;
        }
        long price = price(choice);
        if (price < 0) {
            executeChoice(player, island, store, run, choice);
            return;
        }
        confirm(player, island, store, run, choice, price);
    }

    private void confirm(Player player, Island island, OneBlockProgressStore store, OneBlockRun run, Choice choice, long price) {
        var quoted = run.game.rules;
        int rank = run.game.rank();
        var detail = confirmation(run.game, choice, price);
        sky.commands().confirm(player, messages.text(player, "oneblock.blueprint-title"), detail, viewer -> {
            if (!valid(viewer, island, choice, run) || rank != run.game.rank() || quoted != store.rules(viewer.getUniqueId())
                    || price != price(choice)
                    || !detail.equals(confirmation(run.game, choice, price))) {
                messages.send(viewer, "oneblock.invalid");
                return;
            }
            executeChoice(viewer, island, store, run, choice);
        });
    }

    private Component confirmation(OneBlockGame j, Choice c, long price) {
        if (!c.id().isEmpty()) return Component.text(OneBlockActions.quote(j, c));
        return switch (c.action()) {
            case ABANDON -> messages.render("oneblock.abandon", j.get(BOSS), j.get(WAVE));
            default -> messages.render("oneblock.confirm", c.action().name(), c.amount(), c.value(), price);
        };
    }

    private boolean valid(Player viewer, Island island, Choice c, OneBlockRun run) {
        var loc = viewer.getLocation();
        if (!island.sameIsland(sky.at(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockZ()))) return false;
        if (OneBlockEngine.role(sky, loc.getWorld()) != c.role() || !viewer.getUniqueId().equals(run.game.player)) return false;
        return !isDungeon(run.game, c) || near(viewer, island, run.game, c);
    }

    private void executeChoice(Player p, Island island, OneBlockProgressStore store, OneBlockRun run, Choice c) {
        if (c.role() == Role.END && run.anchor(Role.END).gateActive() && !store.ledger.gate(island.id(), run.game.rules).open()) {
            messages.send(p, "oneblock.sealed");
            return;
        }
        if (isRealm(run.game, c) && run.anchor(c.role()).containerStage() >= 0) {
            messages.send(p, "oneblock.cargo");
            return;
        }
        if (c.action() == Action.REBIRTH && run.hasCargo()) {
            messages.send(p, "oneblock.cargo");
            return;
        }
        if (c.action() == Action.REBIRTH) run.freeze();
        commit(p, island, store, run, c);
    }

    private void commit(Player p, Island island, OneBlockProgressStore store, OneBlockRun run, Choice c) {
        sky.exclusive(island, p.getUniqueId(), "", () -> plugin.scheduler().supplyOnEntity(p, () -> {
            if (!valid(p, island, c, run) || !run.accepts(store.rules(p.getUniqueId()), c.action())) return CompletableFuture.completedFuture(false);
            if (c.action() == Action.WITHDRAW) return withdraw(store, run, c);
            return store.decide(run, c);
        }).thenCompose(stage -> stage)).whenComplete((ok, error) -> {
            if (error != null) failure(p, error);
            else if (!ok) messages.send(p, "oneblock.invalid");
            else plugin.scheduler().runOnEntity(p, () -> {
                if (run.retired || !p.isOnline() || !valid(p, island, c, run)) return;
                engine.refresh(p, island);
                if (isDungeon(run.game, c) && !encounters.resume(p, island, run)) messages.send(p, "oneblock.resume");
                status(p, store, run, c.role());
            }, null);
        });
    }

    private CompletableFuture<Boolean> withdraw(OneBlockProgressStore store, OneBlockRun run, Choice c) {
        OneBlockGame j = run.game;
        EconomyLedgerService service = plugin.get(EconomyLedgerService.class);
        var currency = service.currencies().require(sky.currency());
        CompletableFuture<Boolean> reserved = j.get(PAYOUT) == 0 ? store.decide(run, c)
                : CompletableFuture.completedFuture(j.get(PAYOUT) == c.value());
        return reserved.thenCompose(ok -> {
            if (!ok) return CompletableFuture.completedFuture(false);
            long seq = j.get(TRANSFER);
            UUID tx = UUID.nameUUIDFromBytes(("oneblock:" + j.rules.storage + ":" + j.player + ":" + seq).getBytes(StandardCharsets.UTF_8));
            LedgerTransfer transfer = LedgerTransfer.mint(tx, TxChannel.QUEST, plugin.getName(), j.player,
                    AccountId.player(j.player), currency, j.get(PAYOUT), "oneblock");
            return service.durableReceipt(tx).thenCompose(receipt -> receipt == null
                    ? service.submit(transfer) : CompletableFuture.<TransferResult>completedFuture(receipt)).thenCompose(result -> {
                if (!(result instanceof TransferResult.Committed paid)) return CompletableFuture.completedFuture(false);
                return service.confirm(paid).thenCompose(done ->
                        store.decide(run, new Choice(Action.PAID, 0, seq, c.role())));
            });
        });
    }

    private void status(Player p, OneBlockProgressStore store, OneBlockRun run, Role role) {
        var j = run.game;
        var live = run.anchor(role);
        if (j.vanilla()) {
            p.sendMessage(messages.render("oneblock.status", engine.phase(live).titleComponent(), live.minedCount(), live.stage()));
            return;
        }
        p.sendMessage(messages.render("oneblock.summary", j.rank(), j.get(PROGRESS), j.required(), j.get(OW),
                j.overworld(), j.get(NE), j.nether(), j.get(DUE), j.ready(), j.get(LEFT)));
        var balances = new java.util.ArrayList<String>();
        OneBlockActions.balances(j, balances);
        for (var line : balances) p.sendMessage(Component.text(line));
        var route = j.rules.route;
        if (route.selectable(j) || route.chooseHome(j) || route.compass(j)) {
            for (int i = 0; i < route.offers; i++) {
                p.sendMessage(messages.render("oneblock.option", i + 1, route.phase(OneBlockRoutes.candidate(j, i)).titleComponent()));
            }
        }
        if (j.on(OneBlockServices.Kind.GATE)) {
            var gate = store.ledger.gate(j.island, j.rules);
            p.sendMessage(messages.render("oneblock.gate", gate.frames(), j.rules.portal.required, gate.open()));
        }
        if (j.expedition != null) p.sendMessage(messages.render("oneblock.trial", j.get(WAVE), j.waves(), j.get(LEFT)));
    }

    private void books(Player p, OneBlockGame j) {
        p.sendMessage(messages.render("oneblock.books", j.get(MINTED), j.get(SPENT), j.get(TAXED),
                j.get(EXPORTED), j.get(IMPORTED), j.get(TRADED), j.get(PAYOUT), j.get(JACKPOT), j.get(COINS)));
    }

    private void market(Player p, OneBlockProgressStore store, OneBlockGame game, long after) {
        boolean open = game.on(OneBlockServices.Kind.MARKET);
        store.listings(after, p.getUniqueId(), open).whenComplete((lots, error) -> plugin.scheduler().runOnEntity(p, () -> {
            if (error != null) failure(p, error);
            else {
                if (open) p.sendMessage(messages.render("oneblock.exchange", OneBlockLedger.marketIds(game.rules)));
                else messages.send(p, "oneblock.orders");
                for (var lot : lots) {
                    var item = game.rules.symbols.assets.get(lot.item());
                    String label = item == null ? lot.item() : item.caption();
                    p.sendMessage(messages.render("oneblock.lot", lot.id(), label, lot.price(), lot.seller()));
                }
            }
        }, null));
    }

    private void failure(Player p, Throwable error) {
        plugin.getSLF4JLogger().warn("OneBlock decision failed for {}", p.getUniqueId(), error);
        messages.send(p, "oneblock.failed");
    }
}

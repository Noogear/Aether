package com.aether.sky.addon.oneblock;

import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.addon.oneblock.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.OneBlockGame.Role;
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

import static com.aether.sky.addon.oneblock.OneBlockGame.Stat.*;

final class OneBlockCommands {
    private enum Utility { MENU, HELP, PREVIEW, FRAME, UNFRAME, RESUME, ASSIST, BOOKS, MARKET }

    private static final java.util.Map<String, Utility> UTILITIES = java.util.Arrays.stream(Utility.values())
            .collect(java.util.stream.Collectors.toUnmodifiableMap(v -> v.name().toLowerCase(Locale.ROOT), v -> v));
    private static final java.util.Set<String> PUBLIC = java.util.Set.of("path", "compass", "claim", "rebirth",
            "contribute", "sell", "buy", "withdraw", "abandon", "cancel", "collect");
    private final OneBlockPlugin plugin;
    private final SkyService sky;
    private final MessageBundle messages;
    private final OneBlockEngine engine;
    private final OneBlockEncounters encounters;
    private final Supplier<@Nullable OneBlockProgressStore> database;

    OneBlockCommands(OneBlockPlugin plugin, SkyService sky, MessageBundle messages, OneBlockEngine engine,
                     OneBlockEncounters encounters, Supplier<@Nullable OneBlockProgressStore> database) {
        this.plugin = plugin;
        this.sky = sky;
        this.messages = messages;
        this.engine = engine;
        this.encounters = encounters;
        this.database = database;
    }

    List<String> suggestions(Player player) {
        var store = database.get();
        return store == null ? List.of() : store.rules(player.getUniqueId()).commands;
    }

    static List<String> allowed(OneBlockPack rules) {
        var commands = new java.util.ArrayList<>(List.of("books", "help", "board"));
        if (rules.on(OneBlockServices.Kind.MENU)) commands.add("menu");
        if (rules.on(OneBlockServices.Kind.PREVIEW)) commands.add("preview");
        if (!rules.entries.isEmpty()) commands.addAll(List.of("use", "catalog"));
        if (rules.tracks.enabled) commands.add("rebirth");
        if (rules.tracks.enabled || !rules.mechanics.encounters.isEmpty()) commands.add("claim");
        if (rules.route.offers > 0) commands.addAll(List.of("path", "compass"));
        services(rules, commands);
        return List.copyOf(commands);
    }

    private static void services(OneBlockPack rules, List<String> commands) {
        if (rules.on(OneBlockServices.Kind.GATE)) commands.addAll(List.of("frame", "unframe", "contribute"));
        if (rules.on(OneBlockServices.Kind.MARKET)) commands.addAll(List.of("market", "sell", "buy", "cancel", "collect"));
        if (rules.on(OneBlockServices.Kind.BRIDGE)) commands.add("withdraw");
        if (!rules.expeditions.dungeons.isEmpty()) {
            commands.addAll(List.of("resume", "abandon"));
            if (rules.on(OneBlockServices.Kind.ASSIST)) commands.add("assist");
        }
    }

    void execute(Player player, String args) {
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
        if ("board".equals(parts[0])) {
            switchBoard(player, island, store, parts, role);
            return;
        }
        run.game.frame.role = role;
        if (!accessible(run.game, parts[0])) {
            messages.send(player, "oneblock.invalid");
            return;
        }
        try {
            if (utility(player, island, store, run, parts, role)) return;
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

    private boolean accessible(OneBlockGame j, String key) {
        if (j.rules.commands.contains(key)) return switch (key) {
            case "menu" -> j.on(OneBlockServices.Kind.MENU);
            case "preview" -> j.on(OneBlockServices.Kind.PREVIEW);
            case "frame", "contribute" -> j.on(OneBlockServices.Kind.GATE);
            case "assist" -> j.on(OneBlockServices.Kind.ASSIST);
            default -> true;
        };
        return switch (key) {
            case "withdraw" -> j.get(PAYOUT) != 0;
            case "abandon", "resume" -> j.get(BOSS) != 0;
            case "market", "cancel", "collect" -> true;
            default -> false;
        };
    }

    private boolean utility(Player p, Island island, OneBlockProgressStore store, OneBlockRun run, String[] parts, Role role) {
        run.game.frame.role = role;
        if (parts[0].equals("catalog") && parts.length == 1) {
            p.sendMessage(Component.text(sky.commands().command("ob", "use …")));
            for (var line : OneBlockActions.catalog(run.game)) p.sendMessage(Component.text(line));
            return true;
        }
        Utility command = UTILITIES.get(parts[0]);
        if (command == null) return false;
        switch (command) {
            case MENU -> OneBlockMenus.open(sky, p, run.game, parts);
            case BOOKS -> books(p, run.game);
            case MARKET -> market(p, store, run.game, parts.length == 1 ? 0 : Long.parseLong(parts[1]));
            case HELP -> p.sendMessage(messages.render("oneblock.help", String.join(" · ", run.game.rules.commands)));
            case PREVIEW -> engine.forecast(p, island, run.anchor(role));
            case FRAME, UNFRAME -> socket(p, island, role, store, command == Utility.UNFRAME);
            case RESUME -> {
                if (!encounters.resume(p, island, run)) messages.send(p, "oneblock.resume");
            }
            case ASSIST -> {
                run.assisting = !run.assisting;
                p.sendMessage(messages.render("oneblock.assist", run.assisting));
            }
        }
        return true;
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

    static boolean utility(String command) { return UTILITIES.containsKey(command); }

    static @Nullable Choice parse(OneBlockPack pack, String[] parts, Role role) {
        if (parts.length > 0 && parts[0].equals("use")) return OneBlockEntries.parse(pack.entries, parts, role);
        return utilityChoice(parts, role);
    }

    static @Nullable Choice utilityChoice(String[] parts, Role role) {
        if (parts.length < 1 || parts.length > 3 || !PUBLIC.contains(parts[0])) return null;
        Action action = Action.valueOf(parts[0].toUpperCase(Locale.ROOT));
        int required = switch (action) {
            case SELL, BUY -> 3;
            case PATH, COMPASS, CONTRIBUTE, CANCEL, WITHDRAW -> 2;
            default -> 1;
        };
        if (parts.length != required && !(action == Action.REBIRTH && parts.length == 2)) return null;
        return arguments(parts, role, action);
    }

    private static @Nullable Choice arguments(String[] parts, Role role, Action action) {
        if (action == Action.CANCEL || action == Action.WITHDRAW) {
            return new Choice(action, 0, Long.parseLong(parts[1]), role);
        }
        if (action == Action.BUY) return new Choice(action, Integer.parseInt(parts[2]), Long.parseLong(parts[1]), role);
        int count = parts.length < 2 ? 0 : Integer.parseInt(parts[1]);
        long value = parts.length < 3 ? 0 : Long.parseLong(parts[2]);
        if (count < 0 || value < 0) return null;
        return new Choice(action, count, value, role);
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

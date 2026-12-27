package com.aether.sky.app;

import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.TextParams;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyProblem;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

final class SkyCommands implements SkyCommandRegistry {
    private record Pending(UUID bound, String token, Consumer<Player> action) {}
    private static final Key RETURN_HUD = Key.key("aethersky", "return_home");
    private static final Set<String> HIDDEN_PLAYER_BRANCHES = Set.of("search", "coopselect", "homeedit", "addhome", "roleedit");
    private static final List<String> HELP_BRANCHES = List.of(
            "menu", "go", "homes", "team", "invite", "coop", "perms", "settings", "upgrade", "bank", "warp", "biome", "decor"
    );

    private final AetherRegistry<BiConsumer<Player, String>> players = AetherRegistry.create("sky_player_cmds");
    private final AetherRegistry<BiConsumer<CommandSender, String>> admins = AetherRegistry.create("sky_admin_cmds");
    private final Map<String, Function<Player, List<String>>> playerSuggest = new ConcurrentHashMap<>();
    private final Map<String, Function<CommandSender, List<String>>> adminSuggest = new ConcurrentHashMap<>();
    private final Cache<UUID, Pending> pending = Caffeine.newBuilder()
            .maximumSize(4096).expireAfterWrite(Duration.ofSeconds(45)).build();
    private final SkyRuntime sky;
    private final CooldownStore cooldowns;

    SkyCommands(SkyRuntime sky) {
        this.sky = sky;
        cooldowns = sky.plugin.get(CooldownStore.class);
    }

    void install() {
        sky.team.install(this);
        var settings = new SkySettings(sky);
        settings.install(this);
        player("addhome", settings::addHome);
        sky.adminCommands.install(this);
        registerCoreBranches();
        sky.menus.submission("sky_confirm", this::applyConfirm);
        AetherBrigadier.register(sky.plugin, registrar -> {
            registrar.register(playerRoot().build(), sky.text(null, "sky"), List.of("island"));
            registrar.register(adminRoot().build(), sky.text(null, "admin"));
        });
    }

    private void registerCoreBranches() {
        player("menu", (p, args) -> sky.menus.open(p, sky.member(p.getUniqueId()) == null ? "gallery" : "hub"));
        player("help", (p, args) -> help(p));
        player("create", this::create);
        player("preview", sky.blueprints::preview);
        player("go", this::home);
        player("reset", this::reset);
        player("delete", this::delete);
        player("snapshot", this::snapshot);
        player("rollback", this::rollback);
        player("snapshots", (p, arg) -> sky.menus.snapshots(p));
        for (String name : List.of("settings", "perms", "economy", "danger", "homes", "team", "advanced")) {
            player(name, (p, args) -> sky.menus.open(p, name));
        }
    }

    private LiteralArgumentBuilder<CommandSourceStack> playerRoot() {
        var root = Commands.literal("is").requires(AetherBrigadier.requirePermission("aethersky.use"));
        root.executes(ctx -> {
            if (ctx.getSource().getSender() instanceof Player p) run(p, "", "");
            else ctx.getSource().getSender().sendMessage(sky.message("ingame"));
            return 1;
        });
        for (String name : players.primaryKeyPaths()) {
            if (HIDDEN_PLAYER_BRANCHES.contains(name)) continue;
            var arg = Commands.argument("value", StringArgumentType.greedyString());
            var suggest = playerSuggest.get(name);
            if (suggest != null) {
                arg.suggests(AetherBrigadier.suggestStrings(ctx ->
                        ctx.getSource().getSender() instanceof Player p ? suggest.apply(p) : List.of()));
            }
            root.then(Commands.literal(name)
                    .executes(ctx -> dispatchPlayer(ctx.getSource(), name, ""))
                    .then(arg.executes(ctx -> dispatchPlayer(ctx.getSource(), name, StringArgumentType.getString(ctx, "value")))));
        }
        return root;
    }

    private LiteralArgumentBuilder<CommandSourceStack> adminRoot() {
        var root = Commands.literal("asky").requires(AetherBrigadier.requirePermission("aethersky.admin"));
        root.executes(ctx -> {
            ctx.getSource().getSender().sendMessage(sky.adminCommands.status(ctx.getSource().getSender()));
            return 1;
        });
        root.then(Commands.literal("status").executes(ctx -> {
            ctx.getSource().getSender().sendMessage(sky.adminCommands.status(ctx.getSource().getSender()));
            return 1;
        }));
        for (String name : admins.primaryKeyPaths()) {
            var arg = Commands.argument("value", StringArgumentType.greedyString());
            var suggest = adminSuggest.get(name);
            if (suggest != null) {
                arg.suggests(AetherBrigadier.suggestStrings(ctx -> suggest.apply(ctx.getSource().getSender())));
            }
            root.then(Commands.literal(name)
                    .executes(ctx -> dispatchAdmin(ctx.getSource(), name, ""))
                    .then(arg.executes(ctx -> dispatchAdmin(ctx.getSource(), name, StringArgumentType.getString(ctx, "value")))));
        }
        return root;
    }

    private int dispatchPlayer(CommandSourceStack source, String branch, String args) {
        if (source.getSender() instanceof Player player) executePlayer(player, branch, args.strip());
        else source.getSender().sendMessage(sky.message("player-only"));
        return 1;
    }

    private int dispatchAdmin(CommandSourceStack source, String branch, String args) {
        CommandSender sender = source.getSender();
        if (!sky.ready() && !SkyAdminCommands.WORKS_BEFORE_READY.contains(branch)) {
            sender.sendMessage(sky.message("loading"));
            return 0;
        }
        try {
            admins.require(branch).accept(sender, args.strip());
        } catch (RuntimeException ex) {
            failure(sender, ex);
        }
        return 1;
    }

    @Override public void run(Player player, String branch, String args) { executePlayer(player, branch, args); }

    private void invokePlayer(Player player, String branch, String args) {
        if (!player.hasPermission("aethersky.use")) throw new SkyProblem("errors.command");
        if (branch.isEmpty()) smart(player);
        else players.require(branch).accept(player, args);
    }

    private void executePlayer(Player player, String branch, String args) {
        if (!sky.ready()) {
            player.sendMessage(sky.message("loading"));
            return;
        }
        Island member = sky.member(player.getUniqueId());
        if (sky.plugin.scheduler().isOnEntityThread(player)
                && (member == null || sky.repo.cached(member.id()) != null)) {
            try {
                invokePlayer(player, branch, args);
            } catch (RuntimeException ex) {
                failure(player, ex);
            }
            return;
        }
        var task = member == null ? CompletableFuture.completedFuture(null) : sky.repo.load(member.id());
        sky.menus.nav.duringTransition(player.getUniqueId(), () ->
            task.thenCompose(v -> sky.plugin.scheduler().<Void>supplyOnEntity(player, () -> {
                invokePlayer(player, branch, args);
                return null;
            }))).exceptionally(ex -> failure(player, ex));
    }

    private void smart(Player p) {
        Island island = sky.member(p.getUniqueId());
        if (island == null) {
            sky.menus.open(p, "gallery");
            return;
        }
        String mode = sky.storage().players().current(p).prefs().mode();
        var current = sky.at(p.getLocation());
        if ("menu".equals(mode) || ("smart".equals(mode) && current != null && current.id().equals(island.id()))) {
            sky.menus.open(p, "hub");
        } else home(p, "");
    }

    private void create(Player p, String key) {
        if (key.isBlank()) {
            sky.menus.open(p, "gallery");
            return;
        }
        String id = key.split(" ")[0];
        var blueprint = sky.blueprints.blueprint(id);
        if (blueprint.priceMinor() == 0L) {
            done(p, sky.lifecycle.create(p, id));
            return;
        }
        String cost = sky.formatMoney(blueprint.priceMinor(), blueprint.currency());
        confirm(p, sky.text(p, "choose"), sky.message("menus.cost", cost), () -> done(p, sky.lifecycle.create(p, id)));
    }

    private void reset(Player p, String arg) {
        Island island = island(p);
        String key = arg.split(" ")[0];
        var blueprint = sky.blueprints.blueprint(key.isBlank() ? island.blueprint() : key);
        String cost = sky.formatMoney(sky.lifecycle.resetCost(blueprint), blueprint.currency());
        String title = sky.text(p, "reset-cost", cost);
        Component info = sky.message("menus.reset-info", sky.storage().players().current(p).progress().resets());
        confirm(p, title, info, () -> done(p, sky.lifecycle.reset(p, island, blueprint)));
    }

    private void delete(Player p, String arg) {
        Island island = island(p);
        UUID actor = p.getUniqueId();
        if (!island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank == null) {
            confirmDelete(p, island, 0L, null);
            return;
        }
        sky.menus.nav.openAfter(p, sky.plugin.scheduler(), bank.balanceAsync(island.id()), balance -> {
            Island latest = sky.member(actor);
            if (latest != null && latest.sameIsland(island) && latest.owner().equals(actor)) {
                confirmDelete(p, latest, balance, bank.currency());
            }
        }).exceptionally(ex -> failure(p, ex));
    }

    private void confirmDelete(Player p, Island island, long balance, @Nullable CurrencyId bankCurrency) {
        Component info = balance > 0L
                ? sky.message("menus.delete-info-bank", sky.formatMoney(balance, bankCurrency))
                : sky.message("menus.delete-info");
        confirm(p, sky.text(p, "delete"), info, () -> done(p, sky.lifecycle.delete(island.id(), p.getUniqueId())));
    }

    private void home(Player p, String name) {
        var data = sky.access.require(p, "");
        sky.lifecycle.home(p, data, name, true).thenAccept(ok -> {
            if (ok) {
                sky.plugin.get(HudArbitrator.class).setActionBar(p.getUniqueId(), RETURN_HUD, 60,
                        sky.message("returned", data.name), 3000L);
                p.sendMessage(link(p, sky.message("open"), "menu", ""));
            } else p.sendMessage(sky.message("cancelled"));
        }).exceptionally(ex -> failure(p, ex));
    }

    private void help(Player p) {
        p.sendMessage(sky.message("help-title").colorIfAbsent(NamedTextColor.AQUA));
        for (String name : HELP_BRANCHES) {
            if (players.contains(name)) {
                p.sendMessage(link(p, sky.message("command", "is " + name), name, ""));
            }
        }
    }

    Island island(Player p) {
        Island island = sky.member(p.getUniqueId());
        if (island == null) throw new SkyProblem("errors.membership");
        return island;
    }

    @Override public Registration player(String name, BiConsumer<Player, String> action) { return players.register(name, action); }

    @Override
    public Registration player(String name, BiConsumer<Player, String> action, Function<Player, List<String>> suggestions) {
        playerSuggest.put(name, suggestions);
        Registration reg = players.register(name, action);
        return () -> {
            playerSuggest.remove(name, suggestions);
            reg.close();
        };
    }

    @Override public Registration admin(String name, BiConsumer<CommandSender, String> action) { return admins.register(name, action); }

    @Override
    public Registration admin(String name, BiConsumer<CommandSender, String> action, Function<CommandSender, List<String>> suggestions) {
        adminSuggest.put(name, suggestions);
        Registration reg = admins.register(name, action);
        return () -> {
            adminSuggest.remove(name, suggestions);
            reg.close();
        };
    }

    @Override public Set<String> commands() { return players.primaryKeyPaths(); }
    Set<String> adminCommands() { return admins.primaryKeyPaths(); }

    @Override
    public String command(String branch, String args) {
        if (!players.contains(branch)) throw new SkyProblem("errors.extension");
        return "/is " + branch + (args.isBlank() ? "" : " " + args);
    }

    Component link(Player viewer, Component text, String branch, String args) {
        return sky.message("link", text).colorIfAbsent(NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(command(branch, args)));
    }

    @Override
    public void confirm(Player player, String title, Component detail, Runnable onConfirm) {
        Island island = sky.member(player.getUniqueId());
        UUID bound = island == null ? player.getUniqueId() : island.id();
        arm(player, bound, title, detail, ignored -> onConfirm.run());
    }

    void review(Player p, UUID island, String title, String info, Consumer<Player> apply) {
        arm(p, island, title, Component.text(info), apply);
    }

    private void arm(Player p, UUID bound, String title, Component info, Consumer<Player> apply) {
        String token = UUID.randomUUID().toString();
        pending.put(p.getUniqueId(), new Pending(bound, token, apply));
        sky.menus.open(p, "confirm", Map.of("token", token, "title", title), TextParams.ofComponents(Map.of("dialog.detail", info)));
    }

    private void applyConfirm(Player p, Map<String, String> args) {
        Pending armed = pending.asMap().remove(p.getUniqueId());
        String token = args.getOrDefault("token", "");
        Island island = sky.member(p.getUniqueId());
        UUID bound = island == null ? p.getUniqueId() : island.id();
        if (armed == null || !armed.token.equals(token) || !armed.bound.equals(bound)) {
            throw new SkyProblem("errors.stale");
        }
        armed.action.accept(p);
    }

    @Override
    public void done(Player player, CompletableFuture<?> action) {
        action.whenComplete((v, ex) -> {
            if (ex != null) failure(player, ex);
            else player.sendMessage(sky.message("done").colorIfAbsent(NamedTextColor.GREEN));
        });
    }

    @Nullable Void failure(CommandSender sender, Throwable ex) {
        sender.sendMessage(errorMessage(sender, ex));
        return null;
    }

    Component errorMessage(CommandSender sender, Throwable ex) {
        while (ex instanceof CompletionException && ex.getCause() != null) ex = ex.getCause();
        boolean known = ex instanceof IllegalArgumentException || ex instanceof SkyProblem;
        if (!known && !(ex instanceof java.util.concurrent.CancellationException)) sky.log(ex);
        Player viewer = sender instanceof Player p ? p : null;
        Component detail;
        if (ex instanceof SkyProblem problem) {
            var args = problem.values();
            if (problem.key().equals("errors.denied")) args[0] = sky.labels.flagLabel(viewer, (String) args[0]);
            detail = sky.message(problem.key(), args);
        } else {
            detail = sky.message(known ? "errors.invalid" : "errors.failed");
        }
        Component message = sky.message("error", detail).colorIfAbsent(NamedTextColor.RED);
        if (viewer != null) {
            message = message.append(link(viewer, sky.message("help"), "help", ""));
        }
        return message;
    }

    private void snapshot(Player p, String args) {
        Island island = island(p);
        if (!p.hasPermission("aethersky.snapshot") || !island.owner().equals(p.getUniqueId())) {
            throw new SkyProblem("errors.snapshot-owner");
        }
        int cd = sky.config.costs().snapshotCooldown();
        if (cd > 0 && !cooldowns.tryAcquire(p.getUniqueId(), "sky.snapshot", Duration.ofSeconds(cd))) {
            throw new SkyProblem("errors.cooldown", cd);
        }
        done(p, sky.lifecycle.snapshot(island.id(), p.getUniqueId()));
    }

    private void rollback(Player p, String arg) {
        if (!p.hasPermission("aethersky.rollback")) throw new SkyProblem("errors.rollback");
        if (arg.isEmpty()) {
            sky.menus.snapshots(p);
            return;
        }
        String name = arg.split(" ")[0];
        Island island = island(p);
        confirm(p, sky.text(p, "rollback"), sky.message("menus.rollback-info", name),
                () -> done(p, sky.lifecycle.rollback(island.id(), p.getUniqueId(), name)));
    }
}

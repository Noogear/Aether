package com.aether.sky.app;

import com.aether.sky.api.SkyProblem;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.TypeRegistry;
import com.aether.engine.ui.menu.SlotConfirmTracker;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyCommandRegistry;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class SkyCommands implements SkyCommandRegistry {
    private record Pending(String action, UUID island, String token, SlotConfirmTracker timer, @Nullable Consumer<Player> apply) {}
    private final TypeRegistry<BiConsumer<Player, String>> players = new TypeRegistry<>();
    private final TypeRegistry<BiConsumer<Player, String>> admins = new TypeRegistry<>();
    private final Cache<UUID, Pending> pending = Caffeine.newBuilder().maximumSize(4096).expireAfterWrite(Duration.ofSeconds(45)).build();
    private final java.util.concurrent.atomic.AtomicBoolean archiving = new java.util.concurrent.atomic.AtomicBoolean();
    private final SkyRuntime sky;

    SkyCommands(SkyRuntime sky) { this.sky = sky; }

    void install() {
        sky.team.install(this);
        new SkySettings(sky).install(this);
        player("menu", (p, args) -> sky.menus.open(p, sky.member(p.getUniqueId()) == null ? "gallery" : "hub"));
        player("help", (p, args) -> help(p));
        player("create", (p, key) -> {
            if (key.isBlank()) sky.menus.open(p, "gallery");
            else {
                String id = key.split(" ")[0];
                var blueprint = sky.blueprints.blueprint(id);
                if (blueprint.priceMinor() == 0 || confirm(p, "create " + id, key, sky.text(p, "menus.cost", blueprint.priceMinor()))) {
                    done(p, sky.lifecycle.create(p, id));
                }
            }
        });
        player("preview", sky.blueprints::preview);
        player("go", this::home);
        player("reset", (p, arg) -> {
            Island island = island(p);
            String key = arg.split(" ")[0];
            if (key.startsWith("confirm-")) key = "";
            var blueprint = sky.blueprints.blueprint(key.isBlank() ? island.blueprint() : key);
            String title = sky.text(p, "reset-cost", sky.lifecycle.resetCost(blueprint));
            if (confirm(p, "reset " + blueprint.id(), arg, title)) done(p, sky.lifecycle.reset(p, island, blueprint));
        });
        player("delete", (p, arg) -> {
            if (confirm(p, "delete", arg, sky.text(p, "delete"))) done(p, sky.lifecycle.delete(island(p).id(), p.getUniqueId()));
        });
        player("snapshot", this::snapshot);
        player("rollback", this::rollback);
        player("snapshots", (p, arg) -> sky.menus.snapshots(p));
        for (String name : List.of("settings", "perms", "economy", "danger", "homes", "team", "advanced")) {
            player(name, (p, args) -> sky.menus.open(p, name, Map.of("filter", args)));
        }
        player("apply", this::apply);
        installAdmin();
        AetherBrigadier.register(sky.plugin, registrar -> {
            registrar.register(root(false).build(), sky.text(null, "sky"), List.of("island"));
            registrar.register(root(true).build(), sky.text(null, "admin"));
        });
    }

    private void installAdmin() {
        admin("setspawn", (p, arg) -> sky.presence.setSpawn(p));
        admin("wand", (p, arg) -> sky.blueprints.wand(p));
        admin("saveblueprint", sky.blueprints::save);
        admin("import", sky.blueprints::importFile);
        admin("undelete", (p, arg) -> done(p, sky.lifecycle.undelete(UUID.fromString(arg))));
        admin("purge", this::purge);
        admin("size", this::size);
        admin("why", this::why);
    }

    private LiteralArgumentBuilder<CommandSourceStack> root(boolean admin) {
        var root = Commands.literal(admin ? "asky" : "is").requires(AetherBrigadier.requirePermission(admin ? "aethersky.admin" : "aethersky.use"));
        var branches = admin ? admins : players;
        root.executes(ctx -> {
            if (admin) ctx.getSource().getSender().sendMessage(status(ctx.getSource()));
            else if (ctx.getSource().getSender() instanceof Player p) run(p, "", "");
            else ctx.getSource().getSender().sendMessage(sky.text(null, "ingame"));
            return 1;
        });
        if (admin) {
            root.then(Commands.literal("backup").executes(ctx -> backup(ctx.getSource().getSender())));
            root.then(Commands.literal("status").executes(ctx -> {
                ctx.getSource().getSender().sendMessage(status(ctx.getSource()));
                return 1;
            }));
        }
        for (String name : branches.primaryKeys()) {
            var arg = Commands.argument("value", StringArgumentType.greedyString());
            if (Set.of("invite", "kick", "coop", "ban", "visit", "transfer").contains(name)) arg.suggests(AetherBrigadier.suggestOnlinePlayers());
            root.then(Commands.literal(name).executes(ctx -> dispatch(ctx.getSource(), admin, name, ""))
                    .then(arg.executes(ctx -> dispatch(ctx.getSource(), admin, name, StringArgumentType.getString(ctx, "value")))));
        }
        return root;
    }

    private int backup(org.bukkit.command.CommandSender sender) {
        Player p = sender instanceof Player player ? player : null;
        if (!sky.ready() || !archiving.compareAndSet(false, true)) {
            sender.sendMessage(sky.text(p, "backup-busy"));
            return 0;
        }
        var bank = com.aether.engine.runtime.AetherServiceHub.find(com.aether.sky.api.IslandBankService.class);
        var books = bank == null ? CompletableFuture.completedFuture(0) : bank.flushContributions();
        CompletableFuture.allOf(sky.players.store.flushAsync(), sky.journal.flushAll(), books)
                .thenCompose(v -> sky.storage().writeAsync(sky.archive::capture)).whenComplete((file, failure) -> {
                    archiving.set(false);
                    if (failure != null) sky.log(failure);
                    sender.sendMessage(failure == null ? sky.text(p, "archived", file) : sky.text(p, "errors.failed"));
                });
        return 1;
    }

    private String status(CommandSourceStack source) {
        var p = source.getSender() instanceof Player player ? player : null;
        return sky.text(p, "status", sky.text(p, sky.ready() ? "ready" : "standby"), String.join(sky.text(p, "divider"), admins.primaryKeys()));
    }

    private int dispatch(CommandSourceStack source, boolean admin, String branch, String args) {
        if (source.getSender() instanceof Player player) execute(player, admin, branch, args.strip());
        else source.getSender().sendMessage(sky.text(null, "player-only"));
        return 1;
    }

    @Override public void run(Player player, String branch, String args) { execute(player, false, branch, args); }

    private void execute(Player player, boolean admin, String branch, String args) {
        if (!sky.ready()) {
            player.sendMessage(sky.text(player, "loading"));
            return;
        }
        Island member = sky.member(player.getUniqueId());
        var task = member == null ? CompletableFuture.completedFuture(null) : sky.repo.load(member.id());
        task.thenCompose(v -> sky.plugin.scheduler().supplyOnEntity(player, () -> {
            if (!player.hasPermission(admin ? "aethersky.admin" : "aethersky.use")) throw new SkyProblem("errors.command");
            if (branch.isEmpty()) smart(player);
            else (admin ? admins : players).require(branch).accept(player, args);
            return (Void) null;
        })).exceptionally(ex -> failure(player, ex));
    }

    private void smart(Player p) {
        Island island = sky.member(p.getUniqueId());
        if (island == null) {
            sky.menus.open(p, "gallery");
            return;
        }
        String mode = sky.players.current(p).prefs().mode();
        var current = sky.at(p.getLocation());
        if (mode.equals("menu") || (mode.equals("smart") && current != null && current.id().equals(island.id()))) sky.menus.open(p, "hub");
        else home(p, "");
    }

    private void home(Player p, String name) {
        var data = require(p, "home");
        sky.lifecycle.home(p, data, name, true).thenAccept(ok -> {
            if (ok) {
                p.sendActionBar(Component.text(sky.text(p, "returned", data.name)));
                p.sendMessage(link(p, sky.text(p, "open"), "menu", ""));
            } else p.sendMessage(sky.text(p, "cancelled"));
        }).exceptionally(ex -> failure(p, ex));
    }

    private void help(Player p) {
        p.sendMessage(Component.text(sky.text(p, "help-title"), NamedTextColor.AQUA));
        for (String name : List.of("menu", "go", "team", "invite", "coop", "perms", "settings", "upgrade", "bank", "warp", "biome", "decor")) {
            if (players.contains(name)) p.sendMessage(link(p, sky.text(p, "command", "is " + name), name, ""));
        }
    }

    Island island(Player p) {
        Island island = sky.member(p.getUniqueId());
        if (island == null) throw new SkyProblem("errors.membership");
        return island;
    }

    IslandData require(Player p, String key) {
        IslandData data = sky.repo.cached(island(p).id());
        UUID actor = p.getUniqueId();
        if (data == null || !data.members.containsKey(actor) || !sky.flags.allowed(data, actor, key)) throw new SkyProblem("errors.denied", key);
        return data;
    }

    @Override public Registration player(String name, BiConsumer<Player, String> action) { return players.register(name, action); }
    @Override public Registration admin(String name, BiConsumer<Player, String> action) { return admins.register(name, action); }
    @Override public Set<String> commands() { return players.primaryKeys(); }

    @Override
    public String command(String branch, String args) {
        if (!players.contains(branch)) throw new SkyProblem("errors.extension");
        return "/is " + branch + (args.isBlank() ? "" : " " + args);
    }

    Component link(Player viewer, String text, String branch, String args) {
        return Component.text(sky.text(viewer, "link", text), NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(command(branch, args)));
    }

    @Override
    public boolean confirm(Player p, String action, String args, String title) {
        UUID id = p.getUniqueId();
        Island island = sky.member(id);
        UUID bound = island == null ? id : island.id();
        var armed = pending.asMap().remove(id);
        if (armed != null && armed.apply == null && armed.action.equals(action) && armed.island.equals(bound) && armed.timer.isArmed(0)
                && args.endsWith("confirm-" + armed.token)) return true;
        arm(p, bound, action, title, details(p, action, title), null);
        return false;
    }

    void review(Player p, UUID island, String title, String info, Consumer<Player> apply) {
        arm(p, island, "apply", title, info, apply);
    }

    private void apply(Player p, String args) {
        var armed = pending.asMap().remove(p.getUniqueId());
        if (armed == null || armed.apply == null || !armed.island.equals(island(p).id())
                || !armed.timer.isArmed(0) || !args.equals("confirm-" + armed.token)) throw new SkyProblem("errors.stale");
        armed.apply.accept(p);
    }

    private void arm(Player p, UUID bound, String action, String title, String info, @Nullable Consumer<Player> apply) {
        String token = UUID.randomUUID().toString();
        var timer = new SlotConfirmTracker();
        timer.arm(0, 45_000);
        pending.put(p.getUniqueId(), new Pending(action, bound, token, timer, apply));
        String command = (action.startsWith("purge ") ? "asky " : "is ") + action + " confirm-" + token;
        sky.menus.open(p, "confirm", Map.of("action", command, "title", title, "info", info));
    }

    private String details(Player p, String action, String title) {
        if (action.startsWith("reset ")) return sky.text(p, "menus.reset-info", sky.resets(p.getUniqueId()));
        if (action.equals("delete")) return sky.text(p, "menus.delete-info");
        if (action.startsWith("purge ")) return sky.text(p, "menus.purge-info", action.substring(6));
        if (action.startsWith("rollback ")) return sky.text(p, "menus.rollback-info", action.substring(9));
        return sky.text(p, "menus.confirm", title);
    }

    @Override
    public void done(Player player, CompletableFuture<?> action) {
        action.whenComplete((v, ex) -> {
            if (ex != null) failure(player, ex);
            else player.sendMessage(Component.text(sky.text(player, "done"), NamedTextColor.GREEN));
        });
    }

    @Nullable Void failure(Player player, Throwable ex) {
        while (ex instanceof java.util.concurrent.CompletionException && ex.getCause() != null) ex = ex.getCause();
        boolean known = ex instanceof IllegalArgumentException || ex instanceof SkyProblem;
        if (!known && !(ex instanceof java.util.concurrent.CancellationException)) sky.log(ex);
        String detail;
        if (ex instanceof SkyProblem problem) detail = problem.describe(sky, player);
        else if (known && ("errors.priority".equals(ex.getMessage()) || "errors.hierarchy".equals(ex.getMessage()))) {
            detail = sky.text(player, ex.getMessage());
        } else detail = sky.text(player, known ? "errors.invalid" : "errors.failed");
        player.sendMessage(Component.text(sky.text(player, "error", detail), NamedTextColor.RED).append(link(player, sky.text(player, "help"), "help", "")));
        return null;
    }

    private void snapshot(Player p, String args) {
        if (!p.hasPermission("aethersky.snapshot") || !island(p).owner().equals(p.getUniqueId())) throw new SkyProblem("errors.snapshot-owner");
        done(p, sky.lifecycle.snapshot(island(p).id(), p.getUniqueId()));
    }

    private void rollback(Player p, String arg) {
        if (!p.hasPermission("aethersky.rollback")) throw new SkyProblem("errors.rollback");
        if (arg.isEmpty()) {
            sky.menus.snapshots(p);
            return;
        }
        String name = arg.split(" ")[0];
        if (confirm(p, "rollback " + name, arg, sky.text(p, "rollback"))) done(p, sky.lifecycle.rollback(island(p).id(), p.getUniqueId(), name));
    }

    private void purge(Player p, String arg) {
        UUID id = UUID.fromString(arg.split(" ")[0]);
        if (confirm(p, "purge " + id, arg, sky.text(p, "purge"))) done(p, sky.lifecycle.purge(id));
    }

    private void size(Player p, String arg) {
        String[] parts = arg.split(" ");
        UUID id = parts.length > 1 ? UUID.fromString(parts[0]) : island(p).id();
        done(p, sky.geometry().setSizeChunks(id, Integer.parseInt(parts[parts.length - 1])));
    }

    private void why(Player p, String key) {
        Island at = sky.at(p.getLocation());
        if (at == null) throw new SkyProblem("errors.stand");
        var data = sky.repo.cached(at.id());
        if (data == null) throw new SkyProblem("loading");
        var flags = sky.flags;
        flags.id(key);
        if (key.equals("environment")) throw new SkyProblem("errors.invalid");
        UUID actor = p.getUniqueId();
        String role = data.role(actor);
        boolean frozen = sky.lifecycle.frozen.contains(at.id());
        boolean allowed = !frozen && flags.allowed(data, actor, key);
        boolean bypass = !frozen && !allowed && sky.gate.physical(key) && sky.gate.bypass(p, data, key);
        String reason = frozen ? sky.text(p, "access.frozen") : bypass ? sky.text(p, "access.bypass") : reason(p, data, key);
        allowed |= bypass;
        p.sendMessage(sky.text(p, "access.diagnosis", sky.roleName(p, role), PermissionScope.label(sky, p, key),
                sky.text(p, allowed ? "yes" : "no"), reason, at.id()));
    }

    private String reason(Player p, IslandData data, String key) {
        var actor = p.getUniqueId();
        if (!data.mayEnter(actor)) return sky.text(p, data.bans.contains(actor) ? "access.banned" : "access.from-lock");
        if (sky.flags.environment(key)) return sky.text(p, "access.from-rule");
        if (!data.members.containsKey(actor) && sky.flags.restricted(key)) return sky.text(p, "access.formal");
        if (data.owner.equals(actor)) return sky.roleName(p, "owner");
        var target = data.members.containsKey(actor) ? actor.toString() : data.role(actor);
        var scope = PermissionScope.of(sky.flags, data, target);
        return scope.origin(sky, p, scope.explain(key));
    }
}

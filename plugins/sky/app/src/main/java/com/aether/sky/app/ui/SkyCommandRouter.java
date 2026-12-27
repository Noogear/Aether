package com.aether.sky.app.ui;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.runtime.SkyRuntime;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

final class SkyCommandRouter implements SkyCommandRegistry {
    final CommandConfirmations confirmations;
    private static final Set<String> HIDDEN_PLAYER_BRANCHES = Set.of("search", "coopselect", "homeedit", "addhome", "templateedit");
    private final AetherRegistry<BiConsumer<Player, String>> players = AetherRegistry.create("sky_player_cmds");
    private final AetherRegistry<BiConsumer<CommandSender, String>> admins = AetherRegistry.create("sky_admin_cmds");
    private final Map<String, Function<Player, List<String>>> playerSuggest = new ConcurrentHashMap<>();
    private final Map<String, Function<CommandSender, List<String>>> adminSuggest = new ConcurrentHashMap<>();
    private final SkyUi ui;
    private final SkyRuntime sky;

    SkyCommandRouter(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        confirmations = new CommandConfirmations(ui);
    }

    void install() {
        AetherBrigadier.register(sky.plugin, registrar -> {
            registrar.register(playerRoot().build(), sky.text(null, "sky"), List.of("island"));
            registrar.register(adminRoot().build(), sky.text(null, "admin"));
        });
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
            ctx.getSource().getSender().sendMessage(ui.adminCommands.status(ctx.getSource().getSender()));
            return 1;
        });
        root.then(Commands.literal("status").executes(ctx -> {
            ctx.getSource().getSender().sendMessage(ui.adminCommands.status(ctx.getSource().getSender()));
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
        if (source.getSender() instanceof Player player) run(player, branch, args.strip());
        else source.getSender().sendMessage(sky.message("player-only"));
        return 1;
    }

    private int dispatchAdmin(CommandSourceStack source, String branch, String args) {
        CommandSender sender = source.getSender();
        if (!sky.ready() && !AdminCommands.WORKS_BEFORE_READY.contains(branch)) {
            sender.sendMessage(sky.message("loading"));
            return 0;
        }
        try {
            admins.require(branch).accept(sender, args.strip());
        } catch (RuntimeException ex) {
            sky.feedback.failure(sender, ex);
        }
        return 1;
    }

    private void invokePlayer(Player player, String branch, String args) {
        if (!player.hasPermission("aethersky.use")) throw new SkyProblem("errors.command");
        if (branch.isEmpty()) ui.homes.openDefault(player);
        else players.require(branch).accept(player, args);
    }

    @Override
    public void run(Player player, String branch, String args) {
        if (!sky.ready()) {
            player.sendMessage(sky.message("loading"));
            return;
        }
        Island member = sky.member(player.getUniqueId());
        if (sky.plugin.scheduler().isOnEntityThread(player)
                && (member == null || sky.repository().cached(member.id()) != null)) {
            try {
                invokePlayer(player, branch, args);
            } catch (RuntimeException ex) {
                sky.feedback.failure(player, ex);
            }
            return;
        }
        var task = member == null ? CompletableFuture.completedFuture(null) : sky.repository().load(member.id());
        ui.menus.nav.duringTransition(player.getUniqueId(), () ->
            task.thenCompose(v -> sky.plugin.scheduler().<Void>supplyOnEntity(player, () -> {
                invokePlayer(player, branch, args);
                return null;
            }))).exceptionally(ex -> sky.feedback.failure(player, ex));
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

    @Override
    public void confirm(Player player, String title, Component detail, Consumer<Player> onConfirm) {
        Island island = sky.member(player.getUniqueId());
        confirmations.arm(player, island == null ? null : island.id(), false, title, detail, onConfirm);
    }

    void review(Player p, UUID island, String title, String info, Consumer<Player> apply) {
        confirmations.arm(p, island, false, title, Component.text(info), apply);
    }

    @Override
    public void done(Player player, CompletableFuture<?> action) {
        action.whenComplete((v, ex) -> {
            if (ex != null) sky.feedback.failure(player, ex);
            else player.sendMessage(sky.message("done").colorIfAbsent(NamedTextColor.GREEN));
        });
    }
}

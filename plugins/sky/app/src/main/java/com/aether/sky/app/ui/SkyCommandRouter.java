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
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

final class SkyCommandRouter implements SkyCommandRegistry {
    final CommandConfirmations confirmations;
    private static final Set<String> HIDDEN_PLAYER_BRANCHES = Set.of("homeedit", "addhome", "templateedit");
    record Branch<T extends CommandSender>(String group, BiConsumer<T, String> action, BiFunction<T, String, List<String>> suggestions) {}
    private String installingGroup = "addons";
    private final AetherRegistry<Branch<Player>> players = AetherRegistry.create("sky_player_cmds");
    private final AetherRegistry<Branch<CommandSender>> admins = AetherRegistry.create("sky_admin_cmds");
    private final CommandSuggestions suggestions;
    private final SkyUi ui;
    private final SkyRuntime sky;

    SkyCommandRouter(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        suggestions = new CommandSuggestions(sky);
        confirmations = new CommandConfirmations(ui);
    }

    void install() {
        AetherBrigadier.register(sky.plugin, registrar -> {
            var roots = sky.config().commands();
            registrar.register(playerRoot().build(), sky.text(null, "sky"), roots.playerAliases());
            registrar.register(adminRoot().build(), sky.text(null, "admin"), roots.adminAliases());
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> playerRoot() {
        var root = Commands.literal(sky.config().commands().player()).requires(AetherBrigadier.requirePermission("aethersky.use"));
        root.executes(ctx -> {
            if (ctx.getSource().getSender() instanceof Player p) run(p, "", "");
            else ctx.getSource().getSender().sendMessage(sky.message("ingame", "/" + sky.config().commands().player()));
            return 1;
        });
        for (String name : players.primaryKeyPaths()) {
            if (HIDDEN_PLAYER_BRANCHES.contains(name)) continue;
            var arg = Commands.argument("value", StringArgumentType.greedyString());
            arg.suggests(completions(players, name, sender -> sky.ready() && sender instanceof Player p ? p : null));
            root.then(Commands.literal(name)
                    .executes(ctx -> dispatchPlayer(ctx.getSource(), name, ""))
                    .then(arg.executes(ctx -> dispatchPlayer(ctx.getSource(), name, StringArgumentType.getString(ctx, "value")))));
        }
        return root;
    }

    private LiteralArgumentBuilder<CommandSourceStack> adminRoot() {
        var root = Commands.literal(sky.config().commands().admin()).requires(AetherBrigadier.requirePermission("aethersky.admin"));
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
            arg.suggests(completions(admins, name, sender -> adminAvailable(name) ? sender : null));
            root.then(Commands.literal(name)
                    .executes(ctx -> dispatchAdmin(ctx.getSource(), name, ""))
                    .then(arg.executes(ctx -> dispatchAdmin(ctx.getSource(), name, StringArgumentType.getString(ctx, "value")))));
        }
        return root;
    }

    private <T extends CommandSender> SuggestionProvider<CommandSourceStack> completions(
            AetherRegistry<Branch<T>> registry, String name, Function<CommandSender, T> resolve) {
        return (ctx, builder) -> {
            var sender = resolve.apply(ctx.getSource().getSender());
            if (sender == null) return builder.buildFuture();
            var branch = registry.find(name);
            if (branch == null) return builder.buildFuture();
            var values = branch.suggestions().apply(sender, builder.getRemaining());
            return AetherBrigadier.suggestStrings(() -> values).getSuggestions(ctx, builder);
        };
    }

    private int dispatchPlayer(CommandSourceStack source, String branch, String args) {
        if (source.getSender() instanceof Player player) run(player, branch, args.strip());
        else source.getSender().sendMessage(sky.message("player-only"));
        return 1;
    }

    private boolean adminAvailable(String name) {
        return sky.ready() || AdminCommands.WORKS_BEFORE_READY.contains(name);
    }

    private int dispatchAdmin(CommandSourceStack source, String branch, String args) {
        CommandSender sender = source.getSender();
        if (!adminAvailable(branch)) {
            sender.sendMessage(sky.message("loading"));
            return 0;
        }
        try {
            admins.require(branch).action().accept(sender, args.strip());
        } catch (RuntimeException ex) {
            sky.feedback.failure(sender, ex);
        }
        return 1;
    }

    @Override
    public void run(Player player, String branch, String args) {
        run(player, () -> {
            if (branch.isEmpty()) ui.homes.openDefault(player);
            else players.require(branch).action().accept(player, args);
        });
    }

    private static void invokePlayer(Player player, Runnable action) {
        if (!player.hasPermission("aethersky.use")) throw new SkyProblem("errors.command");
        action.run();
    }

    void run(Player player, Runnable action) {
        if (!sky.ready()) {
            player.sendMessage(sky.message("loading"));
            return;
        }
        Island member = sky.member(player.getUniqueId());
        if (sky.plugin.scheduler().isOnEntityThread(player)
                && (member == null || sky.repository().cached(member.id()) != null)) {
            try {
                invokePlayer(player, action);
            } catch (RuntimeException ex) {
                sky.feedback.failure(player, ex);
            }
            return;
        }
        var task = member == null ? CompletableFuture.completedFuture(null) : sky.repository().load(member.id());
        ui.menus.nav.duringTransition(player.getUniqueId(), () ->
            task.thenCompose(v -> sky.plugin.scheduler().<Void>supplyOnEntity(player, () -> {
                invokePlayer(player, action);
                return null;
            }))).exceptionally(ex -> sky.feedback.failure(player, ex));
    }

    void group(String name, Runnable install) {
        installingGroup = name;
        try {
            install.run();
        } finally {
            installingGroup = "addons";
        }
    }

    @Override public Registration player(String name, BiConsumer<Player, String> action) {
        return player(name, action, p -> List.of());
    }

    @Override
    public Registration player(String name, BiConsumer<Player, String> action, Function<Player, List<String>> suggestions) {
        return player(name, action, (p, input) -> this.suggestions.forBranch(p, name, input, suggestions));
    }

    @Override
    public Registration player(String name, BiConsumer<Player, String> action, BiFunction<Player, String, List<String>> suggestions) {
        return players.register(name, new Branch<>(installingGroup, action, suggestions));
    }

    void islandAdmin(String name, BiConsumer<CommandSender, String> action) {
        admin(name, action, (sender, input) -> suggestions.admin(sender, name, input));
    }

    @Override public Registration admin(String name, BiConsumer<CommandSender, String> action) {
        return admin(name, action, (sender, input) -> List.of());
    }

    @Override
    public Registration admin(String name, BiConsumer<CommandSender, String> action, Function<CommandSender, List<String>> suggestions) {
        return admin(name, action, (sender, input) -> suggestions.apply(sender));
    }

    @Override
    public Registration admin(String name, BiConsumer<CommandSender, String> action,
                              BiFunction<CommandSender, String, List<String>> suggestions) {
        return admins.register(name, new Branch<>(installingGroup, action, suggestions));
    }

    @Override public Set<String> commands() { return players.primaryKeyPaths(); }
    List<String> helpSuggestions(String input, List<String> categories, int pageSize) {
        return CommandSuggestions.help(input, categories, pageSize, group -> Math.toIntExact(visible(group).count()));
    }

    List<String> publicCommands(String group) {
        return visible(group).sorted().toList();
    }

    private java.util.stream.Stream<String> visible(String group) {
        return commands().stream().filter(n -> !HIDDEN_PLAYER_BRANCHES.contains(n))
                .filter(n -> group.isEmpty() || inGroup(n, group));
    }

    private boolean inGroup(String name, String group) {
        var branch = players.find(name);
        return branch != null && branch.group().equals(group);
    }
    Set<String> adminCommands() { return admins.primaryKeyPaths(); }

    @Override
    public String adminCommand(String branch) {
        if (!admins.contains(branch)) throw new SkyProblem("errors.extension");
        return "/" + sky.config().commands().admin() + " " + branch;
    }

    @Override
    public String command(String branch, String args) {
        if (!players.contains(branch)) throw new SkyProblem("errors.extension");
        return "/" + sky.config().commands().player() + " " + branch + (args.isBlank() ? "" : " " + args);
    }

    @Override
    public void confirm(Player player, String title, Component detail, Consumer<Player> onConfirm) {
        Island island = sky.member(player.getUniqueId());
        confirmations.arm(player, island == null ? null : island.id(), false, false, title, detail, onConfirm);
    }

    @Override
    public <T> void afterAdminLookup(CommandSender sender, CompletableFuture<T> lookup, Consumer<T> action) {
        var scheduler = sky.plugin.scheduler();
        var reply = scheduler.replyTo(sender);
        Consumer<T> authorized = result -> {
            if (!sky.ready()) throw new SkyProblem("loading");
            if (sender instanceof Player player && !sky.presence.current(player)) return;
            if (!sender.hasPermission("aethersky.admin")) throw new SkyProblem("errors.command");
            action.accept(result);
        };
        // Only online players have the asynchronous permission contract.
        var task = sender instanceof Player ? lookup.thenAccept(authorized)
                : lookup.thenAcceptAsync(authorized, scheduler.senderThread(sender));
        task.exceptionally(error -> {
            reply.accept(sky.feedback.errorMessage(sender, error));
            return null;
        });
    }

    @Override
    public void confirmAdmin(CommandSender sender, String title, Component detail, Consumer<CommandSender> onConfirm) {
        if (!(sender instanceof Player player)) {
            onConfirm.accept(sender);
            return;
        }
        sky.plugin.scheduler().runOnEntity(player, () -> {
            try {
                confirmations.arm(player, null, true, true, title, detail, onConfirm::accept);
            } catch (RuntimeException error) {
                sky.feedback.failure(player, error);
            }
        }, null);
    }

    void danger(Player player, String title, Component detail, Consumer<Player> onConfirm) {
        Island island = sky.access.requireMembership(player);
        confirmations.arm(player, island.id(), false, true, title, detail, onConfirm);
    }

    void review(Player p, UUID island, String title, String info, Consumer<Player> apply) {
        confirmations.arm(p, island, false, false, title, Component.text(info), apply);
    }

    @Override
    public void done(CommandSender sender, CompletableFuture<?> action) {
        action.handle((v, ex) -> ex == null ? sky.message("done").colorIfAbsent(NamedTextColor.GREEN)
                        : sky.feedback.errorMessage(sender, ex))
                .thenAccept(sky.plugin.scheduler().replyTo(sender));
    }
}

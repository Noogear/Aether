package com.aether.sky.api;

import net.kyori.adventure.text.Component;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/** Collects command branches, completions, and confirmation prompts for the two command roots. */
@ThreadSafe
public interface SkyCommandRegistry {
    Registration player(String name, BiConsumer<Player, String> action);
    Registration player(String name, BiConsumer<Player, String> action, Function<Player, List<String>> suggestions);
    /** Suggestions replace the entire greedy argument, including any leading subcommand. */
    Registration player(String name, BiConsumer<Player, String> action, BiFunction<Player, String, List<String>> suggestions);
    Registration admin(String name, BiConsumer<CommandSender, String> action);
    Registration admin(String name, BiConsumer<CommandSender, String> action, Function<CommandSender, List<String>> suggestions);
    /** Suggestions replace the entire greedy argument, including any leading subcommand. */
    Registration admin(String name, BiConsumer<CommandSender, String> action, BiFunction<CommandSender, String, List<String>> suggestions);
    Set<String> commands();
    String adminCommand(String branch);
    String command(String branch, String arguments);
    void confirm(Player player, String title, Component detail, Consumer<Player> onConfirm);
    /** Revalidates the administrator after a lookup. The action must be safe off the player's region thread. */
    <T> void afterAdminLookup(CommandSender sender, CompletableFuture<T> lookup, Consumer<T> action);
    void confirmAdmin(CommandSender sender, String title, Component detail, Consumer<CommandSender> onConfirm);
    void done(CommandSender sender, CompletableFuture<?> action);
    void run(Player player, String branch, String arguments);
}

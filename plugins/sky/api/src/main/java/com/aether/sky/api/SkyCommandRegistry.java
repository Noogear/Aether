package com.aether.sky.api;

import com.aether.core.kernel.ResourceScope.Registration;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.function.BiConsumer;

/** Collects flat command branches before Paper builds the two command roots. */
public interface SkyCommandRegistry {
    Registration player(String name, BiConsumer<Player, String> action);
    Registration admin(String name, BiConsumer<Player, String> action);
    Set<String> commands();
    String command(String branch, String arguments);
    boolean confirm(Player player, String action, String arguments, String title);
    void done(Player player, java.util.concurrent.CompletableFuture<?> action);
    void run(Player player, String branch, String arguments);
}

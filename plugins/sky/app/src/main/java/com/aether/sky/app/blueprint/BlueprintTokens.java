package com.aether.sky.app.blueprint;

import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.IslandSpot;
import org.bukkit.Bukkit;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Sign literals and command arguments are distinct from MiniMessage and never evaluate as markup. */
record BlueprintTokens(String owner, String player, String islandId) {
    record Command(boolean asPlayer, String line) {}

    String sign(String text) {
        return text.replace("<owner>", owner).replace("<player>", player).replace("<island_id>", islandId);
    }

    Command command(String raw, IslandSpot spot) {
        String line = raw.strip();
        boolean playerCommand = line.regionMatches(true, 0, "[PLAYER]", 0, 8)
                || line.regionMatches(true, 0, "[SUDO]", 0, 6);
        if (playerCommand) line = line.substring(line.indexOf(']') + 1).stripLeading();
        if (line.startsWith("/")) line = line.substring(1).stripLeading();
        if (line.isEmpty()) throw new IllegalArgumentException("Empty blueprint command");
        return new Command(playerCommand, sign(line)
                .replace("<world>", spot.world()).replace("<x>", Integer.toString((int) Math.floor(spot.x())))
                .replace("<y>", Integer.toString((int) Math.floor(spot.y())))
                .replace("<z>", Integer.toString((int) Math.floor(spot.z()))));
    }

    static boolean requiresName(String raw) {
        return raw.contains("<owner>") || raw.contains("<player>");
    }

    void execute(AetherPlugin plugin, UUID uid, IslandSpot spot, List<String> commands, boolean nameKnown) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (String raw : commands) {
            if (!nameKnown && requiresName(raw)) {
                plugin.getSLF4JLogger().warn("Skipped name-dependent post-paste command on island {}, unknown owner {}", islandId, uid);
                continue;
            }
            chain = chain.thenCompose(v -> dispatch(plugin, uid, command(raw, spot)))
                    .handle((ok, failure) -> {
                        if (failure != null || !Boolean.TRUE.equals(ok)) {
                            plugin.getSLF4JLogger().warn("Post-paste command failed on island {} for {}", islandId, uid, failure);
                        }
                        return null;
                    });
        }
    }

    private CompletableFuture<Boolean> dispatch(AetherPlugin plugin, UUID uid, Command cmd) {
        if (!cmd.asPlayer) {
            return plugin.scheduler().supplyGlobal(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.line));
        }
        var target = plugin.get(SessionRegistry.class).onlinePlayer(uid);
        if (target == null) return CompletableFuture.completedFuture(false);
        return plugin.scheduler().supplyOnEntity(target, () -> Bukkit.dispatchCommand(target, cmd.line));
    }
}

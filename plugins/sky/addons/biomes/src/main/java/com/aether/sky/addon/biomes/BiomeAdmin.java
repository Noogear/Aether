package com.aether.sky.addon.biomes;

import com.aether.core.kernel.ReloadReport;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

record BiomeAdmin(BiomesPlugin plugin, SkyService sky, BiomeChanges changes, Registry<Biome> registry) {
    void execute(CommandSender sender, String args) {
        String[] parts = args.strip().split(" +");
        switch (parts[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                if (parts.length != 1) throw new SkyProblem("errors.invalid");
                sky.commands().done(sender, plugin.reloadComponentsAsync().thenAccept(report -> {
                    if (report instanceof ReloadReport.Failure f) throw new SkyProblem("admin-reload-failed",
                            f.phase(), String.join(", ", f.errors()));
                }));
            }
            case "chunk" -> chunk(sender, parts);
            case "set" -> set(sender, parts);
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    List<String> suggest(CommandSender sender, String input, List<String> names) {
        String[] parts = input.split(" +", -1);
        if (parts.length == 1) return List.of("set", "chunk", "reload");
        String prefix = input.substring(0, input.length() - parts[parts.length - 1].length());
        if (parts[0].equalsIgnoreCase("chunk") && parts.length == 2) return prefix(prefix, names);
        if (!parts[0].equalsIgnoreCase("set")) return List.of();
        return switch (parts.length) {
            case 2 -> prefix(prefix, plugin.get(PlayerVisibilityService.class).visibleNames(sender));
            case 3 -> prefix(prefix, names);
            case 4 -> {
                List<String> values = new ArrayList<>();
                var key = NamespacedKey.fromString(parts[2]);
                if (key == null) yield List.of();
                for (var world : sky.worlds()) {
                    var spec = sky.dimension(world);
                    if (spec != null && plugin.policy().matches(key, spec.environment())) values.add(prefix + spec.name());
                }
                yield values;
            }
            default -> List.of();
        };
    }

    private static List<String> prefix(String prefix, List<String> values) {
        return values.stream().map(prefix::concat).toList();
    }

    private void chunk(CommandSender sender, String[] parts) {
        if (parts.length != 2) throw new SkyProblem("errors.invalid");
        if (!(sender instanceof Player p)) throw new SkyProblem("player-only");
        var at = p.getLocation();
        var island = sky.at(at.getWorld().getUID(), at.getBlockX(), at.getBlockZ());
        if (island == null) throw new SkyProblem("errors.stand");
        var area = BiomeArea.chunk(at.getBlockX(), at.getBlockZ()).clip(island.area());
        confirm(sender, edit(island, at.getWorld(), parts[1], area), null);
    }

    private void set(CommandSender sender, String[] parts) {
        if (parts.length < 3 || parts.length > 4) throw new SkyProblem("errors.invalid");
        var thread = plugin.scheduler().senderThread(sender);
        sky.resolvePlayerId(parts[1]).thenAcceptAsync(id -> {
            if (!sender.hasPermission("aethersky.admin")) throw new SkyProblem("errors.command");
            var island = sky.member(id);
            if (island == null) throw new SkyProblem("errors.unknown");
            World world = world(parts.length == 4 ? parts[3] : sky.primaryWorld());
            confirm(sender, edit(island, world, parts[2], BiomeArea.island(island.area())), id);
        }, thread).whenComplete((ignored, error) -> {
            if (error != null) sky.commands().done(sender, CompletableFuture.failedFuture(error));
        });
    }

    private void confirm(CommandSender sender, BiomeChanges.Edit edit, @Nullable UUID target) {
        String title = sky.text(sender instanceof Player p ? p : null, "addons.biomes");
        var detail = sky.message("admin-list", edit.island().displayName(), edit.world().getName()).appendNewline()
                .append(sky.message("addons.biome-confirm", BiomesPlugin.biomeName(edit.key()), edit.region().chunkCount(),
                        sky.message("menus.free")));
        sky.commands().confirmAdmin(sender, title, detail, admin -> sky.commands().done(admin,
                changes.admin(edit, admin instanceof Player p ? p.getUniqueId() : null, target)));
    }

    private World world(String dimension) {
        for (var world : sky.worlds()) {
            var spec = sky.dimension(world);
            if (spec != null && spec.name().equalsIgnoreCase(dimension)) return world;
        }
        throw new SkyProblem("errors.world");
    }

    private BiomeChanges.Edit edit(Island island, World world, String raw, BiomeArea area) {
        var key = NamespacedKey.fromString(raw);
        var dimension = sky.dimension(world);
        if (key == null || dimension == null || !plugin.policy().matches(key, dimension.environment())
                || registry.get(key) == null) throw new SkyProblem("addons.biome-error");
        return new BiomeChanges.Edit(island, world, key, registry.getOrThrow(key), area);
    }
}

package com.aether.sky.addon.decor;

import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.addon.decor.DecorPlugin.Action;
import com.aether.sky.addon.decor.DecorPlugin.Element;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.key.Key;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Operator commands use the same action, location, quota and revision rules as the editor. */
record DecorAdmin(DecorPlugin plugin, SkyService sky) {
    private enum Operation {
        LIST, CREATE, REMOVE, CLEAR;
        final String id = name().toLowerCase(Locale.ROOT);
    }

    private static final List<String> OPERATIONS = java.util.Arrays.stream(Operation.values()).map(o -> o.id).toList();

    List<String> suggest(CommandSender sender, String input) {
        var parts = input.split(" +", -1);
        if (parts.length == 1) return List.of("guide", "hologram");
        boolean guide = "guide".equalsIgnoreCase(parts[0]);
        if (!guide && !"hologram".equalsIgnoreCase(parts[0])) return List.of();
        var prefix = input.substring(0, input.lastIndexOf(' ') + 1);
        if (parts.length == 2) return OPERATIONS.stream().map(prefix::concat).toList();
        if (parts.length == 3 && OPERATIONS.contains(parts[1].toLowerCase(Locale.ROOT))) {
            return plugin.get(PlayerVisibilityService.class).visibleNames(sender).stream().map(prefix::concat).toList();
        }
        if (parts.length == 4 && guide && Operation.CREATE.id.equalsIgnoreCase(parts[1])) {
            return plugin.config().allowedActions().stream().filter(action -> action != Action.TEXT)
                    .map(action -> prefix + action.name().toLowerCase(Locale.ROOT)).sorted().toList();
        }
        return List.of();
    }

    void run(CommandSender sender, String raw) {
        String[] fields = raw.strip().split(" +", 4);
        if (fields.length < 3) throw new SkyProblem("addons.decor-usage");
        boolean guide = switch (fields[0].toLowerCase(Locale.ROOT)) {
            case "guide" -> true;
            case "hologram" -> false;
            default -> throw new SkyProblem("addons.decor-usage");
        };
        Operation operation;
        try {
            operation = Operation.valueOf(fields[1].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("addons.decor-usage");
        }
        sky.commands().afterAdminLookup(sender, sky.resolvePlayerId(fields[2]), player -> {
            var island = sky.member(player);
            if (island == null) throw new SkyProblem("errors.island");
            perform(sender, island, guide, operation, fields);
        });
    }

    private void perform(CommandSender sender, Island island, boolean guide, Operation action, String[] fields) {
        String arg = fields.length == 4 ? fields[3] : "";
        switch (action) {
            case LIST -> {
                if (!arg.isEmpty()) throw new SkyProblem("addons.decor-usage");
                var rows = plugin.snapshot(island, guide);
                var reply = plugin.scheduler().replyTo(sender);
                reply.accept(sky.message("addons.decor-count", island.displayName(), rows.size()));
                for (var element : rows) {
                    var spot = element.spot();
                    String location = spot.world() + " " + (int) Math.floor(spot.x()) + " " + (int) Math.floor(spot.y())
                            + " " + (int) Math.floor(spot.z());
                    reply.accept(sky.message("addons.decor-row", element.id(),
                            element.action().name(), plugin.display(element), location));
                }
            }
            case CREATE -> {
                if (!(sender instanceof Player viewer)) throw new SkyProblem("player-only");
                var capture = plugin.scheduler().supplyOnEntity(viewer, () -> create(viewer, island, guide, arg));
                sky.commands().afterAdminLookup(sender, capture, created ->
                        write(sender, island, action.id, created.id().toString(), () -> plugin.commit(island, null, created)));
            }
            case REMOVE -> {
                var old = plugin.required(island, arg);
                if ((old.action() == Action.TEXT) == guide) throw new SkyProblem("addons.stale");
                confirm(sender, island, action.id, old.id().toString(), () -> plugin.commit(island, old, null));
            }
            case CLEAR -> {
                if (!arg.isEmpty()) throw new SkyProblem("addons.decor-usage");
                var rows = plugin.snapshot(island, guide);
                if (rows.isEmpty()) throw new SkyProblem("addons.stale");
                confirm(sender, island, action.id, fields[0] + " " + rows.size(), () -> plugin.clear(island, guide, rows));
            }
        }
    }

    private Element create(Player actor, Island island, boolean guide, String input) {
        var cfg = plugin.config();
        var spot = IslandSpot.capture(sky, island, actor);
        if (!guide) {
            DecorPlugin.validateFields(cfg, Action.TEXT, input, "", "");
            return new Element(UUID.randomUUID(), island.id(), spot, Action.TEXT, input, "", "", UUID.randomUUID());
        }
        String[] parts = input.split(" +", 4);
        if (parts.length != 4) throw new SkyProblem("addons.decor-usage");
        Action action = DecorPlugin.parseAction(parts[0], cfg);
        if (action == Action.TEXT) throw new SkyProblem("addons.decor-usage");
        String label = parts[3];
        String skin = "-".equals(parts[1]) ? actor.getName() : parts[1];
        String target = "-".equals(parts[2]) ? "" : parts[2];
        if (!target.isEmpty() && action != Action.TRAVEL) throw new SkyProblem("addons.decor-usage");
        DecorPlugin.validateFields(cfg, action, label, skin, target);
        return new Element(UUID.randomUUID(), island.id(), spot, action, label, skin, target, UUID.randomUUID());
    }

    private void confirm(CommandSender sender, Island island, String action, String detail,
                         Supplier<CompletableFuture<Void>> work) {
        sky.commands().confirmAdmin(sender, sky.text(sender instanceof Player p ? p : null, "addons.decor"),
                sky.message("addons.decor-delete", island.displayName(), detail),
                admin -> write(admin, island, action, detail, work));
    }

    private void write(CommandSender sender, Island island, String action, String detail,
                       Supplier<CompletableFuture<Void>> work) {
        UUID actor = sender instanceof Player player ? player.getUniqueId() : null;
        sky.commands().done(sender, sky.exclusiveSystem(island, work).thenRun(() ->
                sky.audit().recordCustom(island.id(), actor, island.owner(), Key.key("decor", action), detail)));
    }
}

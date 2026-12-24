package com.aether.sky.app;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.player.SkyPlayerData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

final class SkySettings {
    private final SkyRuntime sky;
    private final SkyCommands cmd;

    SkySettings(SkyRuntime sky) {
        this.sky = sky;
        cmd = sky.commands;
    }

    void install(SkyCommands commands) {
        commands.player("rename", this::rename);
        commands.player("profile", this::profile);
        commands.player("fly", (p, arg) -> preference(p, "fly", arg));
        commands.player("border", (p, arg) -> preference(p, "border", arg));
        commands.player("mode", (p, arg) -> preference(p, "mode", arg));
        commands.player("language", (p, arg) -> preference(p, "language", arg));
        commands.player("open", (p, arg) -> lock(p, false));
        commands.player("lock", (p, arg) -> lock(p, true));
        commands.player("time", (p, arg) -> climate(p, "time", arg));
        commands.player("weather", (p, arg) -> climate(p, "weather", arg));
        commands.player("sethome", this::setHome);
        commands.player("delhome", this::deleteHome);
        commands.player("mainhome", this::mainHome);
        commands.player("renamehome", this::renameHome);
        new PermissionActions(sky).install();
        commands.player("clearvisitors", (p, arg) -> {
            int evicted = clearVisitors(cmd.require(p, "expel"));
            p.sendMessage(sky.message(p, "done").append(net.kyori.adventure.text.Component.text(" (" + evicted + ")")));
        });
        commands.player("inbox", (p, arg) -> sky.menus.open(p, "inbox"));
        commands.player("search", (p, arg) -> sky.menus.open(p, "invite", Map.of("filter", arg)));
        commands.player("coopselect", (p, arg) -> sky.menus.open(p, "invite", Map.of("branch", "coopselect", "filter", arg)));
        commands.player("members", (p, arg) -> sky.menus.people(p, arg));
        commands.player("homeedit", (p, arg) -> sky.menus.open(p, "homeedit", Map.of("home", arg)));
    }

    private void edit(Player p, String permission, Kind kind, Consumer<IslandData> change) {
        var island = cmd.require(p, permission);
        UUID actor = p.getUniqueId();
        cmd.done(p, sky.repo.edit(island.id, actor, kind, d -> {
            if (!sky.flags.allowed(d, actor, permission)) throw new SkyProblem("errors.access");
            change.accept(d);
        }));
    }

    private void rename(Player p, String name) {
        if (name.isBlank()) {
            sky.menus.open(p, "rename");
            return;
        }
        edit(p, "rename", Kind.RENAME, d -> d.name = plain(name, 32));
    }

    private void profile(Player p, String args) {
        if (args.isBlank()) {
            sky.menus.open(p, "profile");
            return;
        }
        String[] parts = args.split("\\|", -1);
        if (parts.length != 4) throw new SkyProblem("errors.pipe");
        String name = plain(parts[0], 32);
        UUID actor = p.getUniqueId();
        edit(p, "settings", Kind.RENAME, d -> {
            if (!name.equals(d.name) && !sky.flags.allowed(d, actor, "rename")) throw new SkyProblem("errors.denied", "rename");
            d.name = name;
            d.meta.put("description", checked(parts[1], 100));
            d.meta.put("welcome", checked(parts[2], 80));
            d.locked = !Boolean.parseBoolean(parts[3]);
            if (d.locked) clearVisitorsAfter(d.id);
        });
    }

    private static String checked(String value, int length) {
        String trimmed = value.strip();
        if (SafeMiniMessage.parseAndValidate(SafeMiniMessage.SafeProfile.PLAIN, trimmed, 0, length, length)
                instanceof SafeMiniMessage.ParseResult.Rejected) {
            throw new SkyProblem("errors.text");
        }
        return trimmed;
    }

    private static String plain(String value, int length) {
        if (value.isBlank()) throw new SkyProblem("errors.blank");
        return checked(value, length);
    }

    private enum Preference { FLY, BORDER, MODE, LANGUAGE }

    private void preference(Player p, String key, String value) {
        var old = sky.players.current(p).prefs();
        String border = old.border();
        String mode = old.mode();
        String language = old.language();
        boolean flying = old.flight();
        switch (Preference.valueOf(key.toUpperCase(Locale.ROOT))) {
            case FLY -> {
                if (!flying) {
                    var at = sky.at(p.getLocation());
                    var data = at == null ? null : sky.repo.cached(at.id());
                    if (data == null || !sky.presence.canFly(p, data)) throw new SkyProblem("errors.flight");
                }
                flying = !flying;
            }
            case BORDER -> border = option(value, border, List.of("blue", "green", "red", "off"));
            case MODE -> mode = option(value, mode, List.of("smart", "go", "menu"));
            case LANGUAGE -> language = option(value, language, new ArrayList<>(sky.messages.locales()));
        }
        var next = new SkyPlayerData.Preferences(language, mode, border, flying);
        sky.players.preferences(p, ignored -> next);
        sky.presence.update(p, true);
        p.sendMessage(sky.message(p, "prefs", sky.text(p, "actions." + mode), sky.text(p, "actions." + border),
                sky.text(p, "actions." + language), sky.text(p, flying ? "yes" : "no")));
    }

    private static String option(String value, String old, List<String> options) {
        if (value.isEmpty()) return options.get((options.indexOf(old) + 1) % options.size());
        if (!options.contains(value)) throw new IllegalArgumentException(String.join(" / ", options));
        return value;
    }

    private void climate(Player p, String key, String value) {
        if (!sky.config.weather()) throw new SkyProblem("errors.climate");
        var options = "time".equals(key) ? List.of("auto", "day", "night") : List.of("auto", "clear", "rain");
        edit(p, "settings", Kind.SETTINGS, d -> d.meta.put(key, option(value, d.meta.getOrDefault(key, "auto"), options)));
    }

    private void lock(Player p, boolean locked) {
        edit(p, "settings", Kind.SETTINGS, d -> {
            d.locked = locked;
            if (locked) clearVisitorsAfter(d.id);
        });
    }

    private void clearVisitorsAfter(UUID id) {
        sky.plugin.scheduler().runGlobalDelayed(2, () -> {
            var data = sky.repo.cached(id);
            if (data != null && data.locked) clearVisitors(data);
        });
    }

    private int clearVisitors(IslandData d) {
        int count = 0;
        for (UUID id : sky.repo.directory.onlinePlayersOnIsland(d.id)) {
            if (d.members.containsKey(id) || d.coop(id)) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                sky.presence.evict(player, d.id).exceptionally(sky::log);
                count++;
            }
        }
        return count;
    }

    private void setHome(Player p, String key) {
        saveHome(p, key, false);
    }

    void addHome(Player p, String key) {
        saveHome(p, key, true);
    }

    private void saveHome(Player p, String key, boolean rejectExisting) {
        String name = key.isBlank() ? "main" : homeName(key);
        Location pos = p.getLocation();
        var data = cmd.require(p, "sethome");
        if (rejectExisting && data.homes.containsKey(name)) throw new SkyProblem("errors.duplicate-home");
        var island = sky.at(pos);
        if (island == null || !island.id().equals(data.id)) throw new SkyProblem("errors.home-location");
        sky.teleports.find(pos, new SafeTeleportService.Options(0, 0, false), loc -> Math.abs(loc.getY() - pos.getY()) <= 1.5)
                .thenAccept(safe -> {
                    if (safe == null) throw new SkyProblem("errors.stand");
                    sky.plugin.scheduler().runOnEntity(p, () -> edit(p, "sethome", Kind.SETTINGS, d -> {
                        if (rejectExisting && d.homes.containsKey(name)) throw new SkyProblem("errors.duplicate-home");
                        if (!d.homes.containsKey(name) && d.homes.size() >= sky.cap(d.view(), "homes", 3)) {
                            throw new SkyProblem("errors.homes");
                        }
                        d.homes.put(name, IslandSpot.at(pos));
                    }), null);
                }).exceptionally(ex -> sky.commands.failure(p, ex));
    }

    private static String homeName(String name) {
        if (!name.matches("[\\p{L}0-9_-]{1,24}")) throw new SkyProblem("errors.home-name");
        return name;
    }

    private void deleteHome(Player p, String args) {
        var data = cmd.require(p, "sethome");
        String name = homeName(args.split(" ")[0]);
        if ("main".equals(name) || name.equals(data.meta.getOrDefault("primary", "main"))) throw new SkyProblem("errors.primary");
        if (!data.homes.containsKey(name)) throw new SkyProblem("errors.home");
        cmd.confirm(p, sky.text(p, "delhome", name), name, () ->
                edit(p, "sethome", Kind.SETTINGS, d -> {
                    if ("main".equals(name) || name.equals(d.meta.getOrDefault("primary", "main"))) {
                        throw new SkyProblem("errors.primary");
                    }
                    d.homes.remove(name);
                }));
    }

    private void mainHome(Player p, String name) {
        edit(p, "sethome", Kind.SETTINGS, d -> {
            if (!d.homes.containsKey(name)) throw new SkyProblem("errors.home");
            d.meta.put("primary", name);
        });
    }

    private void renameHome(Player p, String args) {
        String[] pair = args.split(" ", 2);
        if (pair.length != 2) throw new SkyProblem("errors.rename");
        edit(p, "sethome", Kind.SETTINGS, d -> {
            String old = pair[0], name = homeName(pair[1]);
            if (!d.homes.containsKey(old) || d.homes.containsKey(name) || "main".equals(old)) {
                throw new SkyProblem("errors.invalid-home");
            }
            d.homes.put(name, d.homes.remove(old));
            if (old.equals(d.meta.get("primary"))) d.meta.put("primary", name);
        });
    }
}

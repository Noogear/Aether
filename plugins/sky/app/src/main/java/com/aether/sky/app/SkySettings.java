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
import java.util.concurrent.CompletableFuture;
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
            int evicted = clearVisitors(sky.access.require(p, "expel"));
            p.sendMessage(sky.message(p, "access.cleared-visitors", evicted));
        });
        commands.player("inbox", (p, arg) -> sky.menus.open(p, "inbox"));
        commands.player("search", (p, arg) -> sky.menus.open(p, "invite", Map.of("filter", arg)));
        commands.player("coopselect", (p, arg) -> sky.menus.open(p, "invite", Map.of("branch", "coopselect", "filter", arg)));
        commands.player("members", (p, arg) -> sky.menus.people(p, arg));
        commands.player("homeedit", (p, arg) -> {
            String homeLabel = "main".equals(arg) ? sky.text(p, "main-home") : arg;
            sky.menus.open(p, "homeedit", Map.of("home", arg, "home_label", homeLabel));
        });
    }

    private void editIsland(Player p, String permission, Kind kind, Consumer<IslandData> change) {
        var island = sky.access.require(p, permission);
        UUID actor = p.getUniqueId();
        cmd.done(p, sky.repo.edit(island.id, actor, kind, d -> {
            if (!sky.flags.allowedIsland(d, actor, permission)) throw new SkyProblem("errors.access");
            change.accept(d);
        }));
    }

    private void rename(Player p, String name) {
        if (name.isBlank()) {
            sky.menus.open(p, "rename");
            return;
        }
        editIsland(p, "rename", Kind.RENAME, d -> d.name = plain(name, 32));
    }

    private void profile(Player p, String args) {
        if (args.isBlank()) {
            sky.menus.open(p, "profile");
            return;
        }
        String[] parts = args.split("\\|", -1);
        if (parts.length != 3) throw new SkyProblem("errors.pipe");
        String name = plain(parts[0], 32);
        UUID actor = p.getUniqueId();
        editIsland(p, "settings", Kind.RENAME, d -> {
            if (!name.equals(d.name) && !sky.flags.allowedIsland(d, actor, "rename")) {
                throw new SkyProblem("errors.denied", "rename");
            }
            d.name = name;
            d.meta.put("description", checked(parts[1], 100));
            d.meta.put("welcome", checked(parts[2], 80));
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
        var old = sky.storage().players().current(p).prefs();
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
        sky.storage().players().preferences(p, ignored -> next);
        sky.presence.update(p, true);
        p.sendMessage(sky.message(p, "prefs", sky.text(p, "actions." + mode), sky.text(p, "actions." + border),
                sky.text(p, "actions." + language), sky.text(p, flying ? "yes" : "no")));
    }

    private static String option(String value, String old, List<String> options) {
        if (value.isEmpty()) return options.get((options.indexOf(old) + 1) % options.size());
        if (!options.contains(value)) throw new SkyProblem("errors.invalid");
        return value;
    }

    private void climate(Player p, String key, String value) {
        if (!sky.config.weather()) throw new SkyProblem("errors.climate");
        var options = "time".equals(key) ? List.of("auto", "day", "night") : List.of("auto", "clear", "rain");
        editIsland(p, "settings", Kind.SETTINGS, d -> d.meta.put(key, option(value, d.meta.getOrDefault(key, "auto"), options)));
    }

    private void lock(Player p, boolean locked) {
        var ctx = PermissionActions.requireStandingContext(sky, p, "settings");
        editIsland(p, "settings", Kind.SETTINGS, d -> d.ensureWorld(ctx.worldKey(), sky.flags).locked = locked);
    }

    private int clearVisitors(IslandData d) {
        int count = 0;
        for (UUID id : sky.repo.directory.onlinePlayersOnIsland(d.id)) {
            if (d.members.containsKey(id) || d.coop(id)) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null && !sky.presence.bypass(player)) {
                sky.presence.evict(player, d.id, true).exceptionally(sky::log);
                count++;
            }
        }
        return count;
    }

    private void setHome(Player p, String key) {
        saveHome(p, key, false);
    }

    void addHome(Player p, String key) {
        if (key.isBlank()) throw new SkyProblem("errors.blank");
        saveHome(p, key, true);
    }

    private void saveHome(Player p, String key, boolean rejectExisting) {
        String name = key.isBlank() ? "main" : homeName(key);
        Location pos = p.getLocation();
        String worldKey = sky.skyWorlds.canonicalKey(pos.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.home-location");
        var data = sky.access.require(p, "sethome");
        if (rejectExisting && data.homes.containsKey(name)) throw new SkyProblem("errors.duplicate-home");
        var island = sky.at(pos);
        if (island == null || !island.id().equals(data.id)) throw new SkyProblem("errors.home-location");
        UUID actor = p.getUniqueId();
        cmd.done(p, sky.teleports.find(pos, new SafeTeleportService.Options(0, 0, false),
                        loc -> Math.abs(loc.getY() - pos.getY()) <= 1.5)
                .thenCompose(safe -> commitHome(safe, data.id, actor, worldKey, name, pos, rejectExisting)));
    }

    private CompletableFuture<IslandData> commitHome(
            @org.jspecify.annotations.Nullable Location safe, UUID islandId, UUID actor,
            String worldKey, String name, Location pos, boolean rejectExisting
    ) {
        if (safe == null) return CompletableFuture.failedFuture(new SkyProblem("errors.stand"));
        return sky.repo.edit(islandId, actor, Kind.SETTINGS, d -> {
            if (!sky.flags.allowed(d, worldKey, actor, "sethome")) throw new SkyProblem("errors.access");
            if (rejectExisting && d.homes.containsKey(name)) throw new SkyProblem("errors.duplicate-home");
            IslandSpot previous = d.homes.get(name);
            if (previous != null) requireHomeAccess(d, actor, previous);
            if (previous == null && d.homes.size() >= sky.cap(d.view(), "homes", 3)) {
                throw new SkyProblem("errors.homes");
            }
            d.homes.put(name, IslandSpot.at(pos));
        });
    }

    private static String homeName(String name) {
        if (!name.matches("[\\p{L}0-9_-]{1,24}")) throw new SkyProblem("errors.home-name");
        return name;
    }

    private void requireHomeAccess(IslandData data, UUID actor, IslandSpot spot) {
        String key = sky.skyWorlds.canonicalKey(spot.world());
        if (key == null || !sky.flags.allowed(data, key, actor, "sethome")) throw new SkyProblem("errors.access");
    }

    private void editHome(Player p, UUID islandId, String homeName, Consumer<IslandData> change) {
        UUID actor = p.getUniqueId();
        cmd.done(p, sky.repo.edit(islandId, actor, Kind.SETTINGS, d -> {
            IslandSpot spot = d.homes.get(homeName);
            if (spot == null) throw new SkyProblem("errors.home");
            requireHomeAccess(d, actor, spot);
            change.accept(d);
        }));
    }

    private void deleteHome(Player p, String args) {
        var data = sky.access.require(p, "");
        String name = homeName(args.split(" ")[0]);
        if ("main".equals(name) || name.equals(data.meta.getOrDefault("primary", "main"))) throw new SkyProblem("errors.primary");
        IslandSpot spot = data.homes.get(name);
        if (spot == null) throw new SkyProblem("errors.home");
        String worldKey = sky.skyWorlds.canonicalKey(spot.world());
        if (worldKey == null || !sky.flags.allowed(data, worldKey, p.getUniqueId(), "sethome")) {
            throw new SkyProblem("errors.denied", "sethome");
        }
        cmd.confirm(p, sky.text(p, "delhome", name), name, () -> editHome(p, data.id, name, d -> {
            if ("main".equals(name) || name.equals(d.meta.getOrDefault("primary", "main"))) {
                throw new SkyProblem("errors.primary");
            }
            d.homes.remove(name);
        }));
    }

    private void mainHome(Player p, String name) {
        var data = sky.access.require(p, "");
        editHome(p, data.id, name, d -> d.meta.put("primary", name));
    }

    private void renameHome(Player p, String args) {
        String[] pair = args.split(" ", 2);
        if (pair.length != 2) throw new SkyProblem("errors.rename");
        String old = pair[0];
        String name = homeName(pair[1]);
        if ("main".equals(old)) throw new SkyProblem("errors.invalid-home");
        var data = sky.access.require(p, "");
        editHome(p, data.id, old, d -> {
            if (d.homes.containsKey(name)) throw new SkyProblem("errors.invalid-home");
            d.homes.put(name, d.homes.remove(old));
            if (old.equals(d.meta.get("primary"))) d.meta.put("primary", name);
        });
    }
}

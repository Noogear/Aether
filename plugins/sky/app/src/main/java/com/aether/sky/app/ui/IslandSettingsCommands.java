package com.aether.sky.app.ui;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.player.SkyPlayerData;
import com.aether.sky.app.runtime.SkyRuntime;
import org.bukkit.entity.Player;
import org.bukkit.util.NumberConversions;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

final class IslandSettingsCommands {
    private final SkyUi ui;
    private final SkyRuntime sky;
    private final SkyCommandRouter cmd;

    IslandSettingsCommands(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        cmd = ui.commands;
    }

    void install() {
        cmd.player("rename", this::rename);
        cmd.player("desc", (p, text) -> editIsland(p, "settings", Kind.SETTINGS,
                d -> d.describe(checked(text, 100))));
        cmd.player("profile", this::profile);
        cmd.player("fly", (p, arg) -> preference(p, "fly", arg), p -> List.of("on", "off"));
        cmd.player("border", (p, arg) -> preference(p, "border", arg), p -> List.of("blue", "green", "red", "off"));
        cmd.player("mode", (p, arg) -> preference(p, "mode", arg), p -> List.of("smart", "go", "menu"));
        cmd.player("open", (p, arg) -> lock(p, false));
        cmd.player("lock", (p, arg) -> lock(p, true));
        cmd.player("time", (p, arg) -> climate(p, "time", arg), p -> List.of("auto", "day", "night"));
        cmd.player("weather", (p, arg) -> climate(p, "weather", arg), p -> List.of("auto", "rain", "clear"));
    }

    private void editIsland(Player p, String permission, Kind kind, Consumer<IslandData> change) {
        var island = sky.access.require(p, permission);
        UUID actor = p.getUniqueId();
        cmd.done(p, sky.repository().edit(island.id(), actor, kind, d -> {
            if (!d.members().containsKey(actor) || !sky.flags.allowedIsland(d, actor, permission)) throw new SkyProblem("errors.access");
            change.accept(d);
        }));
    }

    private void rename(Player p, String name) {
        if (name.isBlank()) {
            ui.menus.open(p, "rename");
            return;
        }
        editIsland(p, "rename", Kind.RENAME, d -> d.rename(checkedName(name)));
    }

    private void profile(Player p, String args) {
        if (args.isBlank()) {
            ui.menus.open(p, "profile");
            return;
        }
        String[] parts = args.split("\\|", -1);
        if (parts.length != 3) throw new SkyProblem("errors.pipe");
        profile(p, parts[0], parts[1], parts[2]);
    }

    void profile(Player p, String rawName, String description, String welcome) {
        String name = checkedName(rawName);
        UUID actor = p.getUniqueId();
        editIsland(p, "settings", Kind.RENAME, d -> {
            if (!name.equals(d.name()) && !sky.flags.allowedIsland(d, actor, "rename")) {
                throw new SkyProblem("errors.denied", "rename");
            }
            d.rename(name);
            d.describe(checked(description, 100));
            d.meta().put("welcome", checked(welcome, 80));
        });
    }

    static String checked(String value, int length) {
        return checked(value, 0, length);
    }

    private static String checked(String value, int min, int length) {
        int maxRaw = length * 3;
        var result = SafeMiniMessage.parseAndValidate(SafeMiniMessage.SafeProfile.SAFE_USER, value, min, length, maxRaw);
        if (!(result instanceof SafeMiniMessage.ParseResult.Ok ok) || ok.canonicalRaw().length() > maxRaw) {
            throw new SkyProblem("errors.text");
        }
        return ok.canonicalRaw();
    }

    static String checkedName(String value) {
        if (value.isBlank()) throw new SkyProblem("errors.blank");
        return checked(value, 1, 32);
    }

    private enum Preference { FLY, BORDER, MODE }

    private boolean canFlyHere(Player player) {
        var key = sky.worldDirectory.canonicalKey(player.getWorld());
        if (key == null) return false;
        var entry = sky.gate.active(NumberConversions.floor(player.getX()), NumberConversions.floor(player.getZ()));
        var data = entry == null ? null : sky.repository().cached(entry);
        return data != null && sky.presence.canFly(player, data, key);
    }

    private void preference(Player p, String key, String value) {
        var old = sky.storage().players().current(p).prefs();
        String border = old.border();
        String mode = old.mode();
        boolean flying = old.flight();
        switch (Preference.valueOf(key.toUpperCase(Locale.ROOT))) {
            case FLY -> {
                flying = flightPreference(value, flying);
                if (flying && !canFlyHere(p)) throw new SkyProblem("errors.flight");
            }
            case BORDER -> border = option(value, border, List.of("blue", "green", "red", "off"));
            case MODE -> mode = option(value, mode, List.of("smart", "go", "menu"));
        }
        var next = new SkyPlayerData.Preferences(mode, border, flying);
        sky.storage().players().preferences(p, ignored -> next);
        sky.presence.update(p);
        p.sendMessage(sky.message("prefs", sky.message("actions." + mode), sky.message("actions." + border),
                sky.message(flying ? "yes" : "no")));
    }

    static boolean flightPreference(String value, boolean current) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "" -> !current;
            case "on" -> true;
            case "off" -> false;
            default -> throw new SkyProblem("errors.invalid");
        };
    }

    private static String option(String value, String old, List<String> options) {
        if (value.isEmpty()) return options.get((options.indexOf(old) + 1) % options.size());
        if (!options.contains(value)) throw new SkyProblem("errors.invalid");
        return value;
    }

    private void climate(Player p, String key, String value) {
        if (!sky.config().features().weather()) throw new SkyProblem("errors.climate");
        var options = "time".equals(key) ? List.of("auto", "day", "night") : List.of("auto", "clear", "rain");
        editIsland(p, "settings", Kind.SETTINGS, d -> d.meta().put(key, option(value, d.meta().getOrDefault(key, "auto"), options)));
    }

    private void lock(Player p, boolean locked) {
        var ctx = PermissionCommands.context(sky, p, "settings");
        UUID actor = p.getUniqueId();
        editIsland(p, "settings", Kind.SETTINGS, d -> {
            if (!ctx.data().id().equals(d.id())) throw new SkyProblem("errors.stale");
            PermissionCommands.checkPolicy(sky, d, actor, ctx.policy(), "settings");
            sky.flags.setLocked(d, actor, ctx.worldKey(), locked);
        });
    }
}

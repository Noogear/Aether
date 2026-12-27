package com.aether.sky.app.ui;

import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.runtime.SkyRuntime;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

final class HomeCommands {
    private static final Key RETURN_HUD = Key.key("aethersky", "return_home");
    private final SkyUi ui;
    private final SkyRuntime sky;
    private final SkyCommandRouter cmd;

    HomeCommands(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        cmd = ui.commands;
    }

    void install() {
        cmd.player("go", this::home);
        cmd.player("sethome", (p, key) -> saveHome(p, key, false));
        cmd.player("delhome", this::deleteHome);
        cmd.player("mainhome", this::mainHome);
        cmd.player("renamehome", this::renameHome);
        cmd.player("addhome", (p, key) -> saveHome(p, key, true));
        cmd.player("homeedit", (p, arg) -> {
            String homeLabel = "main".equals(arg) ? sky.text(p, "main-home") : arg;
            ui.menus.open(p, "homeedit", Map.of("home", arg, "home_label", homeLabel));
        });
    }

    void openDefault(Player p) {
        Island island = sky.member(p.getUniqueId());
        if (island == null) {
            ui.menus.open(p, "gallery");
            return;
        }
        String mode = sky.storage().players().current(p).prefs().mode();
        var current = sky.at(p.getLocation());
        if ("menu".equals(mode) || ("smart".equals(mode) && current != null && current.id().equals(island.id()))) {
            ui.menus.open(p, "hub");
        } else home(p, "");
    }

    private void home(Player p, String name) {
        var data = sky.access.require(p, "");
        sky.travel.home(p, data, name, true).thenAccept(ok -> {
            if (ok) {
                sky.plugin.get(HudArbitrator.class).setActionBar(p.getUniqueId(), RETURN_HUD, 60,
                        sky.message("returned", data.name()), 3000L);
                p.sendMessage(sky.feedback.link(sky.message("open"), "menu", ""));
            } else p.sendMessage(sky.message("cancelled"));
        }).exceptionally(ex -> sky.feedback.failure(p, ex));
    }

    private CompletableFuture<IslandData> updateHome(IslandData snapshot, UUID actor, String name, String world,
                                                      Consumer<IslandData> change) {
        var previous = snapshot.homes().get(name);
        String source = previous == null ? null : sky.worldDirectory.requireCanonicalKey(previous.world());
        return sky.access.withAccess(snapshot.view(), world, source, actor, "sethome", current -> {
            var next = current.copy();
            change.accept(next);
            return sky.repository().save(current, next, actor, Kind.SETTINGS);
        });
    }

    private void saveHome(Player p, String key, boolean rejectExisting) {
        if (rejectExisting && key.isBlank()) throw new SkyProblem("errors.blank");
        String name = key.isBlank() ? "main" : homeName(key);
        Location pos = p.getLocation();
        String worldKey = sky.worldDirectory.canonicalKey(pos.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.home-location");
        var data = sky.access.require(p, "sethome");
        if (rejectExisting && data.homes().containsKey(name)) throw new SkyProblem("errors.duplicate-home");
        var island = sky.at(pos);
        if (island == null || !island.id().equals(data.id())) throw new SkyProblem("errors.home-location");
        UUID actor = p.getUniqueId();
        cmd.done(p, sky.teleports.find(pos, new SafeTeleportService.Options(0, 0, false),
                        loc -> Math.abs(loc.getY() - pos.getY()) <= 1.5)
                .thenCompose(safe -> commitHome(safe, data, actor, worldKey, name, rejectExisting)));
    }

    private CompletableFuture<IslandData> commitHome(
            @org.jspecify.annotations.Nullable Location safe, IslandData expected, UUID actor,
            String worldKey, String name, boolean rejectExisting
    ) {
        if (safe == null) return CompletableFuture.failedFuture(new SkyProblem("errors.stand"));
        return updateHome(expected, actor, name, worldKey, d -> {
            if (!d.area().contains(safe.getBlockX(), safe.getBlockZ())) throw new SkyProblem("errors.home-location");
            if (rejectExisting && d.homes().containsKey(name)) throw new SkyProblem("errors.duplicate-home");
            IslandSpot previous = d.homes().get(name);
            if (previous == null && d.homes().size() >= sky.cap(d.view(), "homes", 3)) {
                throw new SkyProblem("errors.homes");
            }
            d.homes().put(name, IslandSpot.at(safe));
        });
    }

    private static String homeName(String name) {
        if (!name.matches("[\\p{L}0-9_-]{1,24}")) throw new SkyProblem("errors.home-name");
        return name;
    }

    private void editHome(Player p, IslandData data, String name, Consumer<IslandData> change) {
        var home = data.homes().get(name);
        if (home == null) throw new SkyProblem("errors.home");
        String world = sky.worldDirectory.requireCanonicalKey(home.world());
        cmd.done(p, updateHome(data, p.getUniqueId(), name, world, change));
    }

    private void deleteHome(Player p, String args) {
        var data = sky.access.require(p, "");
        String name = homeName(args.split(" ")[0]);
        if ("main".equals(name) || name.equals(data.meta().getOrDefault("primary", "main"))) throw new SkyProblem("errors.primary");
        IslandSpot spot = data.homes().get(name);
        if (spot == null) throw new SkyProblem("errors.home");
        String worldKey = sky.worldDirectory.canonicalKey(spot.world());
        if (worldKey == null || !sky.flags.allowed(data, worldKey, p.getUniqueId(), "sethome")) {
            throw new SkyProblem("errors.denied", "sethome");
        }
        cmd.confirm(p, sky.text(p, "delhome", name), Component.text(name), viewer -> editHome(viewer, data, name, d -> {
            if ("main".equals(name) || name.equals(d.meta().getOrDefault("primary", "main"))) {
                throw new SkyProblem("errors.primary");
            }
            d.homes().remove(name);
        }));
    }

    private void mainHome(Player p, String name) {
        var data = sky.access.require(p, "");
        editHome(p, data, name, d -> d.meta().put("primary", name));
    }

    private void renameHome(Player p, String args) {
        String[] pair = args.split(" ", 2);
        if (pair.length != 2) throw new SkyProblem("errors.rename");
        String old = pair[0];
        String name = homeName(pair[1]);
        if ("main".equals(old)) throw new SkyProblem("errors.invalid-home");
        var data = sky.access.require(p, "");
        editHome(p, data, old, d -> {
            if (d.homes().containsKey(name)) throw new SkyProblem("errors.invalid-home");
            d.homes().put(name, d.homes().remove(old));
            if (old.equals(d.meta().get("primary"))) d.meta().put("primary", name);
        });
    }
}

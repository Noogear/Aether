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

import java.util.List;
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
        cmd.player("go", this::home, this::homes);
        cmd.player("home", this::homeAction, this::homeActions);
        cmd.player("sethome", (p, key) -> saveHome(p, key, false, false));
        cmd.player("delhome", this::deleteHome, this::homes);
        cmd.player("mainhome", this::mainHome, this::homes);
        cmd.player("renamehome", this::renameHome, this::homes);
        cmd.internal("addhome", (p, key) -> saveHome(p, key, true, false));
        cmd.internal("homeedit", (p, arg) -> {
            String homeLabel = "main".equals(arg) ? sky.text(p, "main-home") : arg;
            ui.menus.open(p, "homeedit", Map.of("home", arg, "home_label", homeLabel));
        });
    }

    private List<String> homes(Player p) {
        var island = sky.member(p.getUniqueId());
        var entry = island == null ? null : sky.repository().directory.entry(island.id());
        var data = entry == null || entry.frozen() ? null : entry.hot();
        if (data == null) return List.of();
        return data.homes().keySet().stream().filter(name -> !IslandData.VISIT_HOME.equals(name)).sorted().toList();
    }

    private List<String> homeActions(Player p) {
        var options = new java.util.LinkedHashSet<>(List.of("reset", "setvisit", "list"));
        options.addAll(homes(p));
        return List.copyOf(options);
    }

    private void homeAction(Player p, String name) {
        switch (name) {
            case "setvisit" -> saveHome(p, "", false, true);
            case "reset" -> resetHomes(p);
            case "list" -> ui.menus.open(p, "homes");
            default -> home(p, name);
        }
    }

    private void resetHomes(Player p) {
        var data = sky.access.require(p, "");
        UUID actor = p.getUniqueId();
        String world = sky.primaryWorld();
        var main = IslandSpot.at(sky.placement.spawn(
                data.view(), sky.worldDirectory.byName(world)));
        cmd.danger(p, sky.text(p, "menus.reset-homes"), sky.message("menus.reset-homes-info"), viewer ->
                cmd.done(viewer, updateHome(data, actor, "main", world, 0L, d -> {
                    for (var spot : d.homes().values()) {
                        var dimension = sky.worldDirectory.requireCanonicalKey(spot.world());
                        if (!sky.flags.allowed(d, dimension, actor, "sethome")) throw new SkyProblem("errors.denied", "sethome");
                    }
                    d.resetHomes(main);
                })));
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
                sky.plugin.get(HudArbitrator.class).setActionBar(p, RETURN_HUD, 60,
                        sky.message("returned", data.view().displayName(), cmd.command("menu", "")), 3000L);
                p.sendMessage(sky.feedback.link(sky.message("open"), "menu", ""));
            } else p.sendMessage(sky.message("cancelled"));
        }).exceptionally(ex -> sky.feedback.failure(p, ex));
    }

    private CompletableFuture<IslandData> updateHome(IslandData snapshot, UUID actor, String name, String world,
                                                      long quote, Consumer<IslandData> change) {
        var previous = snapshot.homes().get(name);
        String source = previous == null ? null : sky.worldDirectory.requireCanonicalKey(previous.world());
        return sky.access.withAccess(snapshot.view(), world, source, actor, "sethome", current -> {
            var next = current.copy();
            change.accept(next);
            long cost = next.homeCount() > current.homeCount() ? newHomeCost() : 0L;
            if (cost != quote) throw new SkyProblem("errors.stale");
            if (cost == 0L) return sky.repository().save(current, next, actor, Kind.SETTINGS);
            return sky.payments.purchase(actor, current.view(), cost, null, "home", delivered ->
                    sky.repository().save(current, next, actor, Kind.SETTINGS, delivered, () -> {}));
        });
    }

    private void saveHome(Player p, String key, boolean rejectExisting, boolean visit) {
        if (rejectExisting && key.isBlank()) throw new SkyProblem("errors.blank");
        String name = visit ? IslandData.VISIT_HOME : key.isBlank() ? "main" : homeName(key);
        Location pos = p.getLocation();
        String worldKey = sky.worldDirectory.canonicalKey(pos.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.home-location");
        var data = sky.access.require(p, "sethome");
        if (rejectExisting && data.homes().containsKey(name)) throw new SkyProblem("errors.duplicate-home", cmd.command("sethome", ""));
        var island = sky.at(pos);
        if (island == null || !island.id().equals(data.id())) throw new SkyProblem("errors.home-location");
        UUID actor = p.getUniqueId();
        long quote = data.addsMemberHome(name) ? newHomeCost() : 0L;
        Consumer<Player> save = viewer -> cmd.done(viewer, sky.teleports.find(pos, SafeTeleportService.Options.COLUMN,
                        (x, y, z) -> Math.abs(y - pos.getY()) <= 1.5)
                .thenCompose(safe -> commitHome(safe, data, actor, worldKey, name, rejectExisting, quote)));
        if (quote == 0L) save.accept(p);
        else cmd.confirm(p, name, sky.message("menus.cost", sky.formatMoney(quote)), save);
    }

    private long newHomeCost() {
        return sky.payments.preview(sky.config().costs().createHomeMinor());
    }

    private CompletableFuture<IslandData> commitHome(
            @org.jspecify.annotations.Nullable Location safe, IslandData expected, UUID actor,
            String worldKey, String name, boolean rejectExisting, long quote
    ) {
        if (safe == null) return CompletableFuture.failedFuture(new SkyProblem("errors.stand"));
        return updateHome(expected, actor, name, worldKey, quote, d -> {
            if (!d.area().contains(safe.getBlockX(), safe.getBlockZ())) throw new SkyProblem("errors.home-location");
            if (rejectExisting && d.homes().containsKey(name)) throw new SkyProblem("errors.duplicate-home", cmd.command("sethome", ""));
            if (d.addsMemberHome(name) && d.homeCount() >= sky.cap(d.view(), "homes", 3)) {
                throw new SkyProblem("errors.homes");
            }
            d.homes().put(name, IslandSpot.at(safe));
        });
    }

    static String homeName(String name) {
        if (!name.matches("[\\p{L}0-9_-]{1,24}")) throw new SkyProblem("errors.home-name");
        return name;
    }

    private void editHome(Player p, IslandData data, String name, Consumer<IslandData> change) {
        var home = data.homes().get(name);
        if (home == null) throw new SkyProblem("errors.home");
        String world = sky.worldDirectory.requireCanonicalKey(home.world());
        cmd.done(p, updateHome(data, p.getUniqueId(), name, world, 0L, change));
    }

    private void deleteHome(Player p, String args) {
        var data = sky.access.require(p, "");
        String name = homeName(args);
        if ("main".equals(name) || name.equals(data.meta().getOrDefault("primary", "main"))) throw new SkyProblem("errors.primary");
        IslandSpot spot = data.homes().get(name);
        if (spot == null) throw new SkyProblem("errors.home");
        String worldKey = sky.worldDirectory.canonicalKey(spot.world());
        if (worldKey == null || !sky.flags.allowed(data, worldKey, p.getUniqueId(), "sethome")) {
            throw new SkyProblem("errors.denied", "sethome");
        }
        cmd.danger(p, sky.text(p, "delhome", name), Component.text(name), viewer -> editHome(viewer, data, name, d -> {
            if ("main".equals(name) || name.equals(d.meta().getOrDefault("primary", "main"))) {
                throw new SkyProblem("errors.primary");
            }
            d.homes().remove(name);
        }));
    }

    private void mainHome(Player p, String name) {
        var data = sky.access.require(p, "");
        editHome(p, data, homeName(name), d -> d.meta().put("primary", name));
    }

    private void renameHome(Player p, String args) {
        String[] pair = args.split(" +", 2);
        if (pair.length != 2) throw new SkyProblem("errors.rename");
        String old = homeName(pair[0]);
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

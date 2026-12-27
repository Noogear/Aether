package com.aether.sky.app.ui;

import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.runtime.SkyRuntime;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

final class IslandCommands {
    private static final List<String> HELP_BRANCHES = List.of(
            "menu", "go", "homes", "team", "invite", "coop", "perms", "settings", "upgrade", "bank", "warp", "biome", "decor"
    );

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final SkyCommandRouter cmd;
    private final Cooldown snapshotCooldown;

    IslandCommands(SkyUi ui) {
        this.ui = ui;
        cmd = ui.commands;
        sky = ui.runtime;
        snapshotCooldown = sky.plugin.get(CooldownStore.class).timer("sky:snapshot");
    }

    void install() {
        cmd.player("menu", (p, args) -> ui.menus.open(p, sky.member(p.getUniqueId()) == null ? "gallery" : "hub"));
        cmd.player("help", (p, args) -> help(p));
        cmd.player("create", this::create);
        cmd.player("preview", sky.blueprintEditor::preview);
        cmd.player("reset", this::reset);
        cmd.player("delete", this::delete);
        cmd.player("snapshot", this::snapshot);
        cmd.player("rollback", this::rollback);
        cmd.player("snapshots", (p, arg) -> ui.menus.snapshots(p));
        for (String name : List.of("settings", "perms", "economy", "danger", "homes", "team", "advanced")) {
            cmd.player(name, (p, args) -> ui.menus.open(p, name));
        }
    }

    private void create(Player p, String key) {
        if (key.isBlank()) {
            ui.menus.open(p, "gallery");
            return;
        }
        String id = key.split(" ")[0];
        var quote = sky.lifecycle.quote(id, false);
        if (quote.amount() == 0L) {
            cmd.done(p, sky.lifecycle.create(p, quote));
            return;
        }
        String cost = sky.formatMoney(quote.amount(), quote.currency());
        cmd.confirm(p, sky.text(p, "choose"), sky.message("menus.cost", cost), viewer -> cmd.done(viewer, sky.lifecycle.create(viewer, quote)));
    }

    private void reset(Player p, String arg) {
        Island island = sky.access.requireMembership(p);
        String key = arg.split(" ")[0];
        var quote = sky.lifecycle.quote(key.isBlank() ? island.blueprint() : key, true);
        String cost = sky.formatMoney(quote.amount(), quote.currency());
        String title = sky.text(p, "reset-cost", cost);
        Component info = sky.message("menus.reset-info", sky.storage().players().current(p).progress().resets());
        cmd.confirm(p, title, info, viewer -> cmd.done(viewer, sky.lifecycle.reset(viewer, island, quote)));
    }

    private void delete(Player p, String arg) {
        Island island = sky.access.requireMembership(p);
        UUID actor = p.getUniqueId();
        if (!island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank == null) {
            confirmDelete(p, island, 0L, null);
            return;
        }
        ui.menus.nav.openAfter(p, sky.plugin.scheduler(), bank.balanceAsync(island.id()), balance -> {
            Island latest = sky.member(actor);
            if (latest != null && latest.sameIsland(island) && latest.owner().equals(actor)) {
                confirmDelete(p, latest, balance, bank.currency());
            }
        }).exceptionally(ex -> sky.feedback.failure(p, ex));
    }

    private void confirmDelete(Player p, Island island, long balance, @Nullable CurrencyId bankCurrency) {
        Component info = balance > 0L
                ? sky.message("menus.delete-info-bank", sky.formatMoney(balance, bankCurrency))
                : sky.message("menus.delete-info");
        cmd.confirm(p, sky.text(p, "delete"), info, viewer -> cmd.done(viewer, sky.lifecycle.delete(island.id(), viewer.getUniqueId())));
    }

    private void help(Player p) {
        p.sendMessage(sky.message("help-title").colorIfAbsent(NamedTextColor.AQUA));
        for (String name : HELP_BRANCHES) {
            if (cmd.commands().contains(name)) {
                p.sendMessage(sky.feedback.link(sky.message("command", "is " + name), name, ""));
            }
        }
    }

    private void snapshot(Player p, String args) {
        Island island = sky.access.requireMembership(p);
        if (!p.hasPermission("aethersky.snapshot") || !island.owner().equals(p.getUniqueId())) {
            throw new SkyProblem("errors.snapshot-owner");
        }
        int cd = sky.config().costs().snapshotCooldown();
        long wait = snapshotCooldown.acquireOrRemainingSeconds(p.getUniqueId(), cd);
        if (wait == Cooldown.AT_CAPACITY) throw new SkyProblem("errors.cooldown-busy");
        if (wait > 0) throw new SkyProblem("errors.cooldown", wait);
        cmd.done(p, sky.lifecycle.snapshot(island.id(), p.getUniqueId()));
    }

    private void rollback(Player p, String arg) {
        if (!p.hasPermission("aethersky.rollback")) throw new SkyProblem("errors.rollback");
        if (arg.isEmpty()) {
            ui.menus.snapshots(p);
            return;
        }
        String name = arg.split(" ")[0];
        Island island = sky.access.requireMembership(p);
        cmd.confirm(p, sky.text(p, "rollback"), sky.message("menus.rollback-info", name),
                viewer -> {
                    if (!viewer.hasPermission("aethersky.rollback")) throw new SkyProblem("errors.rollback");
                    cmd.done(viewer, sky.lifecycle.rollback(island.id(), viewer.getUniqueId(), name));
                });
    }
}

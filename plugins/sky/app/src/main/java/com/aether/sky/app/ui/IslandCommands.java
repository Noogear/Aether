package com.aether.sky.app.ui;

import com.aether.sky.api.ActionHintRegistry;
import com.aether.sky.api.ActionHintRegistry.Hint;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService.Liquidation;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.runtime.SkyRuntime;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

final class IslandCommands {
    static final int PAGE_SIZE = 8;
    private static final List<String> CATEGORIES = List.of("island", "team", "access", "addons");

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

    void install(ResourceScope scope) {
        var hints = sky.hints();
        scope.own(hints.register(ActionHintRegistry.SNAPSHOT, (p, island) -> new Hint(0,
                Math.max(0, snapshotCooldown.remainingNanos(p.getUniqueId()) / 1_000_000L),
                p.hasPermission("aethersky.snapshot") && island.owner().equals(p.getUniqueId()))));
        scope.own(hints.register(ActionHintRegistry.SET_HOME, (p, island) -> new Hint(
                sky.payments.preview(sky.config().costs().createHomeMinor()), 0,
                sky.allowed(island.id(), p.getWorld(), p.getUniqueId(), "sethome"))));
        scope.own(hints.register(ActionHintRegistry.RESET, this::resetHint));
        cmd.player("hint", this::hint, p -> List.copyOf(hints.actions()));

        cmd.player("menu", (p, args) -> ui.menus.open(p, sky.member(p.getUniqueId()) == null ? "gallery" : "hub"));
        cmd.player("help", this::help, (p, input) -> cmd.helpSuggestions(input, CATEGORIES, PAGE_SIZE));
        cmd.player("spawn", (p, args) -> {
            sky.travel.checkFalling(p);
            sky.spawn.teleport(p).thenAccept(ok -> {
                if (!ok) p.sendMessage(sky.message("cancelled"));
            }).exceptionally(ex -> sky.feedback.failure(p, ex));
        });
        cmd.player("map", (p, args) -> IslandMapPreview.open(sky, p));
        cmd.player("island", (p, args) -> {
            if (!args.equalsIgnoreCase("map")) throw new SkyProblem("errors.invalid");
            IslandMapPreview.open(sky, p);
        }, p -> List.of("map"));
        cmd.player("info", (p, args) -> info(p));
        cmd.player("size", (p, args) -> size(p, sky.access.requireMembership(p)));
        cmd.player("create", this::create, this::blueprints);
        cmd.player("preview", sky.blueprintEditor::preview, this::blueprints);
        cmd.player("reset", this::reset, this::blueprints);
        cmd.player("delete", this::delete);
        cmd.player("snapshot", this::snapshot);
        cmd.player("rollback", this::rollback);
        cmd.player("snapshots", (p, arg) -> ui.menus.snapshots(p));
        for (String name : List.of("settings", "perms", "economy", "danger", "homes", "advanced")) {
            cmd.player(name, (p, args) -> ui.menus.open(p, name));
        }
    }

    private List<String> blueprints(Player player) {
        return sky.blueprints.options().stream().filter(b -> b.unlocked(player)).map(b -> b.id()).toList();
    }

    private Hint resetHint(Player player, Island island) {
        var quote = sky.lifecycle.quote(sky.blueprints.forReset(island.blueprint()).id(), true);
        var progress = sky.storage().players().current(player).progress();
        int uses = quote.blueprint().pricing().maxUses();
        return new Hint(quote.amount(), Math.max(0, progress.resetUntil() - System.currentTimeMillis()),
                player.getUniqueId().equals(island.owner()) && quote.blueprint().unlocked(player)
                        && (uses == 0 || progress.used(quote.blueprint().id()) < uses));
    }

    private void hint(Player p, String name) {
        var island = sky.access.requireMembership(p);
        var hints = sky.hints();
        for (String id : name.isBlank() ? hints.actions() : List.of(name)) {
            var hint = hints.preview(id, p, island);
            var currency = id.equals(ActionHintRegistry.RESET) ? sky.lifecycle.quote(sky.blueprints.forReset(island.blueprint()).id(), true).currency() : sky.currency();
            p.sendMessage(sky.message("action-hint", id, sky.formatMoney(hint.costMinor(), currency),
                    (hint.remainingMillis() + 999) / 1000, sky.message(hint.eligible() ? "yes" : "no")));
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
        var quote = sky.lifecycle.quote(key.isBlank() ? sky.blueprints.forReset(island.blueprint()).id() : key, true);
        String cost = sky.formatMoney(quote.amount(), quote.currency());
        String title = sky.text(p, "reset-cost", cost);
        Component info = sky.message("menus.reset-info", sky.storage().players().current(p).progress().resets());
        cmd.danger(p, title, info, viewer -> cmd.done(viewer, sky.lifecycle.reset(viewer, island, quote)));
    }

    private void delete(Player p, String arg) {
        Island island = sky.access.requireMembership(p);
        UUID actor = p.getUniqueId();
        if (!island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        ui.menus.nav.openAfter(p, sky.plugin.scheduler(), sky.lifecycle.retirement.quote(island), terms -> {
            if (!island.equals(sky.member(actor))) throw new SkyProblem("errors.stale");
            confirmDelete(p, island, terms);
        }).exceptionally(ex -> sky.feedback.failure(p, ex));
    }

    private void confirmDelete(Player p, Island island, @Nullable Liquidation terms) {
        Component info = terms != null && terms.amount() > 0L
                ? sky.message(terms.refundOwner() ? "menus.delete-refund" : "menus.delete-info-bank",
                        sky.formatMoney(terms.amount(), terms.currency()))
                : sky.message("menus.delete-info");
        cmd.danger(p, sky.text(p, "delete"), info, viewer ->
                cmd.done(viewer, sky.lifecycle.delete(island, viewer.getUniqueId(), terms)));
    }

    private void info(Player p) {
        var data = sky.access.require(p, "");
        Island island = data.view();
        p.sendMessage(sky.message("island-info", island.displayName(), sky.feedback.displayName(island.owner()),
                data.members().size(), sky.cap(island, "members", sky.config().limits().defaultMembers())));
        String description = data.description();
        if (!description.isBlank()) {
            p.sendMessage(com.aether.engine.text.SafeMiniMessage.deserialize(
                    com.aether.engine.text.SafeMiniMessage.SafeProfile.SAFE_USER, description));
        }
        size(p, island);
    }

    private void size(Player p, Island island) {
        p.sendMessage(sky.message("island-size", island.area().diameter(), island.area().maxSizeChunks() << 4));
    }

    private void help(Player p, String args) {
        var parts = args.split(" +");
        String group = CATEGORIES.contains(parts[0]) ? parts[0] : "";
        int offset = group.isEmpty() ? 0 : 1;
        int page = page(parts, offset);
        var names = cmd.publicCommands(group);
        int pages = Math.max(1, Math.ceilDiv(names.size(), PAGE_SIZE));
        if (page < 1 || page > pages) throw new SkyProblem("errors.invalid");
        p.sendMessage(sky.message("help-title", page, pages).colorIfAbsent(NamedTextColor.AQUA));
        Component tabs = Component.empty();
        for (String key : CATEGORIES) {
            tabs = tabs.append(sky.feedback.link(sky.message("help-groups." + key), "help", key));
        }
        p.sendMessage(tabs);
        for (String name : names.subList((page - 1) * PAGE_SIZE, Math.min(page * PAGE_SIZE, names.size()))) {
            p.sendMessage(sky.feedback.link(sky.message("command", sky.config().commands().player() + " " + name), name, ""));
        }
        if (page > 1) p.sendMessage(pageLink(group, page - 1));
        if (page < pages) p.sendMessage(pageLink(group, page + 1));
    }

    static int page(String[] parts, int offset) {
        if (parts.length > offset + 1) throw new SkyProblem("errors.invalid");
        if (parts.length == offset || parts[offset].isBlank()) return 1;
        try {
            return Integer.parseInt(parts[offset]);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.invalid");
        }
    }

    private Component pageLink(String group, int page) {
        return sky.feedback.link(sky.message("help-page", page), "help", (group + " " + page).strip());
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
        cmd.danger(p, sky.text(p, "rollback"), sky.message("menus.rollback-info", name),
                viewer -> {
                    if (!viewer.hasPermission("aethersky.rollback")) throw new SkyProblem("errors.rollback");
                    cmd.done(viewer, sky.lifecycle.rollback(island.id(), viewer.getUniqueId(), name));
                });
    }
}

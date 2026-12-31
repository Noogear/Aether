package com.aether.sky.app.ui;

import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.player.SkyPlayerData.Preferences;
import com.aether.sky.app.runtime.SkyRuntime;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

import static com.aether.sky.app.ui.AdminIslands.parts;

final class AdminSystem {
    private final AdminCommands admin;
    private final SkyRuntime sky;

    AdminSystem(AdminCommands admin) {
        this.admin = admin;
        sky = admin.sky;
    }

    void install(SkyCommandRouter cmd) {
        cmd.earlyAdmin("help", (s, arg) -> page(s, sky.config().commands().admin(), cmd.adminCommands().stream().sorted().toList(), arg));
        cmd.earlyAdmin("save", (s, arg) -> database(s, "flush"));
        cmd.earlyAdmin("db", this::database, s -> List.of("status", "flush"));
        cmd.earlyAdmin("doctor", (s, arg) -> admin.reply(s, doctor(), Component::text));
        cmd.earlyAdmin("dump", (s, arg) -> admin.reply(s, doctor().thenApplyAsync(this::dump,
                sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK)), file -> sky.message("admin-dump", file)));
        cmd.admin("inspect", this::inspect);
        cmd.admin("perks", this::perks, s -> List.of("fly"));
        cmd.admin("player", this::player, s -> List.of("info", "border"));
        cmd.admin("perms", (s, a) -> flags(s, a, false));
        cmd.admin("settings", (s, a) -> flags(s, a, true));
        cmd.admin("rules", this::rules, s -> List.of("list", "check"));
    }

    private void database(CommandSender sender, String arg) {
        if (!sky.storageReady()) throw new SkyProblem("loading");
        switch (arg) {
            case "status" -> sender.sendMessage(Component.text(storage()));
            case "flush" -> admin.reply(sender, sky.storage().flushAsync(), v -> sky.message("admin-saved"));
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    private String storage() {
        var storage = sky.storage();
        var pool = sky.db().utilization();
        return "db=" + sky.db().dialect() + " active=" + pool.active() + "/" + pool.total() + " waiting=" + pool.waiting()
                + " pendingPlayers=" + storage.players().store.pendingWrites() + " pendingAudit=" + storage.audit().pending()
                + " pendingActivity=" + storage.retention().pending() + " archiving=" + storage.archive().busy();
    }

    private CompletableFuture<String> doctor() {
        var error = sky.startupError();
        String status = Instant.now() + " ready=" + sky.ready() + " startup="
                + (error == null ? "ok" : error.getClass().getSimpleName()) + " worlds=" + sky.worlds().size()
                + " ledger=" + (AetherServiceHub.find(EconomyLedgerService.class) != null)
                + " bank=" + (AetherServiceHub.find(IslandBankService.class) != null);
        if (!sky.storageReady()) return CompletableFuture.completedFuture(status + " db=unavailable");
        String details = status + "\n" + storage() + (sky.ready() ? "\n" + sky.repository().statistics()
                + " activeIslands=" + sky.islands().size() + " denials=" + sky.gate.denials()
                + " flags=" + sky.flags.orderedFlags().size() : "");
        var t = sky.storage().tables();
        long start = System.nanoTime();
        return sky.db().readAsync(s -> s.queryList("SELECT status,COUNT(*) FROM " + t.islands + " GROUP BY status",
                SqlSession.ParamBinder.NONE, row -> row.getString(1) + "=" + row.getLong(2))).handle((rows, failure) -> {
            if (failure != null) {
                sky.log(failure);
                return details + "\nprobe=failed";
            }
            return details + "\nprobeUs=" + ((System.nanoTime() - start) / 1000L) + " " + String.join(" ", rows);
        });
    }

    private String dump(String report) {
        try {
            var root = Files.createDirectories(sky.plugin.getDataPath().resolve("dumps"));
            var path = Files.createTempFile(root, "sky-" + System.currentTimeMillis() + "-", ".txt");
            Files.writeString(path, report);
            return path.getFileName().toString();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private void inspect(CommandSender sender, String arg) {
        var island = arg.isBlank() ? sky.at(AdminCommands.requirePlayer(sender).getLocation()) : null;
        if (arg.isBlank() && island == null) throw new SkyProblem("errors.stand");
        var target = island == null ? admin.resolveTarget(sender, arg) : CompletableFuture.completedFuture(island);
        admin.reply(sender, target.thenCompose(i -> sky.repository().load(i.id())), d ->
                sky.message("admin-inspect", d.view().displayName(), d.id(), d.slot(), d.version(), d.area().sizeChunks(),
                        d.area().maxSizeChunks(), Instant.ofEpochMilli(sky.lastActiveAt(d.id())).toString(),
                        d.homeCount(), d.coops().size(), d.bans().size()));
    }

    private void perks(CommandSender sender, String input) {
        String[] a = parts(input, 3, 3);
        if (!a[0].equals("fly")) throw new SkyProblem("errors.invalid");
        boolean enabled = AdminCommands.toggle(a[2]);
        preference(sender, a[1], p -> new Preferences(p.mode(), p.border(), enabled));
    }

    private void player(CommandSender sender, String input) {
        String[] a = parts(input, 2, 3);
        if (a[0].equals("info") && a.length == 2) {
            admin.reply(sender, sky.resolvePlayerId(a[1]).thenCompose(id ->
                    sky.storage().players().store.loadAsync(id, "").thenApply(data -> {
                        var island = sky.member(id);
                        return sky.message("admin-player", data.name(), id, island == null ? "-" : island.id(),
                                data.prefs().mode(), data.prefs().border(), data.prefs().flight(), data.progress().resets());
                    })), component -> component);
        } else if (a[0].equals("border") && a.length == 3 && List.of("blue", "green", "red", "off").contains(a[2])) {
            preference(sender, a[1], p -> new Preferences(p.mode(), a[2], p.flight()));
        } else throw new SkyProblem("errors.invalid");
    }

    private void preference(CommandSender sender, String name, UnaryOperator<Preferences> edit) {
        admin.ui.commands.done(sender, sky.resolvePlayerId(name).thenCompose(id -> sky.storage().players().store
                .mutateAsync(id, "", data -> data.preferences(edit.apply(data.prefs())))
                .thenRun(() -> sky.presence.refreshPlayer(id))));
    }

    private void flags(CommandSender sender, String arg, boolean settings) {
        String[] a = arg.split(" +");
        if (!arg.isBlank() && !a[0].equals("list") || a.length > 3) throw new SkyProblem("errors.invalid");
        var keys = sky.flags.orderedFlags().stream().filter(flag -> flag.rule() == settings)
                .filter(flag -> a.length < 2 || a[1].equals("*") || flag.groupKey().equals(a[1]))
                .map(flag -> flag.groupKey() + " / " + flag.key()).sorted().toList();
        page(sender, settings ? "settings" : "perms", keys, a.length > 2 ? a[2] : "");
    }

    private void rules(CommandSender sender, String arg) {
        var a = parts(arg, 1, 3);
        if (a[0].equals("check") && a.length == 2) {
            check(sender, a[1]);
            return;
        }
        if (!a[0].equals("list")) throw new SkyProblem("errors.invalid");
        var rows = new ArrayList<String>();
        var config = sky.flags.requireLive().files().rules();
        for (var slot : ActionSlot.values()) {
            if (a.length > 1 && !a[1].equals("*") && !slot.yamlKey().equals(a[1])) continue;
            for (var rule : config.rulesFor(slot)) {
                rows.add(slot.yamlKey() + " " + String.join(",", rule.targets()) + " → " + rule.permission().primary());
            }
        }
        page(sender, "rules", rows, a.length > 2 ? a[2] : "");
    }

    private void check(CommandSender sender, String name) {
        Material type = Material.matchMaterial(name.toLowerCase(Locale.ROOT));
        if (type == null) throw new SkyProblem("errors.invalid");
        var dim = sender instanceof Player p ? sky.worldDirectory.find(p.getWorld()) : null;
        var classifier = sky.flags.policy(dim == null ? sky.primaryWorld() : dim.key()).classifier();
        sender.sendMessage(sky.message("admin-rules", type.name(), classifier.classifyBreak(type, null).primary().key(),
                classifier.classifyPlace(type, null).primary().key(), classifier.classifyInteractBlock(type, null).primary().key(),
                classifier.classifyPhysical(type, null).primary().key()));
    }

    private void page(CommandSender sender, String title, List<String> lines, String token) {
        int page = token.isBlank() ? 1 : AdminCommands.parseInt(token);
        int total = Math.max(1, (lines.size() + 9) / 10);
        if (page < 1 || page > total) throw new SkyProblem("errors.invalid");
        var content = lines.subList((page - 1) * 10, Math.min(lines.size(), page * 10));
        sender.sendMessage(sky.message("admin-list", title + " " + page + "/" + total, Component.text(String.join("\n", content))));
    }
}

package com.aether.sky.addon.warps;

import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

record WarpCommands(WarpsPlugin plugin, SkyService sky, WarpPlaza plaza, WarpEditors editors) {
    enum Mode {
        LIST, SEARCH, FILTER, CATEGORIES, CATEGORY, POPULAR, PRICE, NAME, FAVORITES, FAV, RANDOM, MY,
        GO, STAR, NEW, SET, EDIT, MOVE, RENAME, DESC, PUBLIC, LOCK, COST, ICON, PASSWORD, WHITELIST, ALLOW, SPONSOR, DELETE
    }
    private enum Admin { DELETE, UNPUBLISH, UNSPONSOR, CLEARMETA, INFO }
    static final List<String> ADMIN = Arrays.stream(Admin.values()).map(v -> v.name().toLowerCase(Locale.ROOT)).toList();
    private static final List<String> ROOT = Arrays.stream(Mode.values()).map(v -> v.name().toLowerCase(Locale.ROOT)).toList();
    private static final List<String> SWITCH = List.of("on", "off");

    private static final Map<String, Mode> MODES = Arrays.stream(Mode.values()).collect(
            java.util.stream.Collectors.toUnmodifiableMap(v -> v.name().toLowerCase(Locale.ROOT), v -> v));

    static @Nullable Mode mode(String name) { return MODES.get(name.toLowerCase(Locale.ROOT)); }

    void command(Player p, String args) {
        String[] parts = args.strip().split(" +", 2);
        Mode operation = mode(parts[0].isEmpty() ? "list" : parts[0]);
        String key = parts.length < 2 ? "" : parts[1];
        switch (operation) {
            case null -> destination(p, args, true);
            case GO -> destination(p, key, false);
            case STAR -> star(p, one(p, key));
            case FAV -> favorites(p, key);
            case FILTER -> sky.views().open(p, "plaza", Map.of());
            case RANDOM -> plugin.requireTravel().random(p, key, sky.text(p, "addons.category"));
            case LIST, SEARCH, POPULAR, PRICE, NAME, FAVORITES -> plaza.browse(p, operation, key);
            case CATEGORY -> {
                if (key.isEmpty()) editors.categories(p, "");
                else if (key.indexOf(' ') >= 0) editors.manage(p, operation, key);
                else plaza.browse(p, operation, key);
            }
            case CATEGORIES -> editors.categories(p, key);
            default -> editors.manage(p, operation, key);
        }
    }

    private void destination(Player p, String args, boolean direct) {
        String[] a = args.strip().split(" +", 3);
        if (a[0].isBlank()) throw new SkyProblem("errors.invalid");
        String secret = a.length == 3 ? a[2] : direct ? "" : null;
        if (a.length == 1 || a[1].equals("-")) {
            plugin.requireTravel().offer(p, one(p, a[0]), secret);
            return;
        }
        resolve(p, a[1], a[0], warp -> plugin.requireTravel().offer(p, warp, secret));
    }

    private void favorites(Player p, String key) {
        String[] a = key.split(" +");
        if (!a[0].equalsIgnoreCase("toggle")) {
            plaza.browse(p, Mode.FAV, key);
            return;
        }
        if (a.length == 2) star(p, one(p, a[1]));
        else if (a.length == 3) resolve(p, a[1], a[2], w -> star(p, w));
        else throw new SkyProblem("errors.invalid");
    }

    private void star(Player p, Warp w) {
        var actor = p.getUniqueId();
        if (!plugin.requireTravel().visible(actor, w)) throw new SkyProblem("addons.ineligible");
        sky.commands().done(p, plugin.requireStore().star(actor, w.id()));
    }

    private Warp one(Player p, String name) {
        var store = plugin.requireStore();
        var byId = store.findId(name);
        if (byId != null) return byId;
        var matches = store.byLabel(name);
        if (matches.size() == 1) {
            var candidate = matches.getFirst();
            var own = sky.member(p.getUniqueId());
            if (own != null && own.id().equals(candidate.island())) return candidate;
            if (candidate.access().published() && plugin.config().directory().published()) return candidate;
            throw new SkyProblem("addons.ineligible");
        }
        Warp found = null;
        for (var w : matches) {
            if (!plugin.requireTravel().visible(p.getUniqueId(), w)) continue;
            if (found != null) throw new SkyProblem("addons.warp-owner-required");
            found = w;
        }
        if (found == null) throw new SkyProblem("addons.ineligible");
        return found;
    }

    private Island owner(UUID user) {
        var island = sky.member(user);
        if (island == null || !island.owner().equals(user)) throw new SkyProblem("addons.ineligible");
        return island;
    }

    private void resolve(Player p, String who, String label, Consumer<Warp> action) {
        plugin.after(p, sky.resolvePlayerId(who), id -> action.accept(plugin.owned(owner(id), label)));
    }

    void admin(CommandSender sender, String args) {
        String[] a = args.strip().split(" +", 3);
        if (a.length != 3 || !ADMIN.contains(a[0].toLowerCase(Locale.ROOT))) throw new SkyProblem("errors.invalid");
        Admin op = Admin.valueOf(a[0].toUpperCase(Locale.ROOT));
        var thread = plugin.scheduler().senderThread(sender);
        sky.resolvePlayerId(a[1]).thenApply(this::owner).thenAcceptAsync(island -> {
            if (!sender.hasPermission("aethersky.admin")) throw new SkyProblem("errors.command");
            Warp warp = plugin.owned(island, a[2]);
            if (op == Admin.INFO) {
                sender.sendMessage(inspect(warp));
                return;
            }
            String action = op.name().toLowerCase(Locale.ROOT);
            String title = sky.commands().adminCommand("warps") + " " + action;
            // Bind confirmation to the exact target and revision, never resolve a reused label after a delay.
            var detail = Component.text(a[1] + " / " + warp.listing().label()).appendNewline().append(inspect(warp));
            sky.commands().confirmAdmin(sender, title, detail, admin -> moderate(admin, island, warp, op, action));
        }, thread).whenComplete((v, error) -> {
            if (error != null) sky.commands().done(sender, CompletableFuture.failedFuture(error));
        });
    }

    private void moderate(CommandSender sender, Island island, Warp warp, Admin op, String action) {
        UUID actor = sender instanceof Player p ? p.getUniqueId() : null;
        var mutation = sky.exclusiveSystem(island, () -> moderate(island, warp, op))
                .thenRun(() -> plugin.audit(warp, actor, "warp_" + action));
        if (op == Admin.UNSPONSOR) {
            var reply = plugin.scheduler().replyTo(sender);
            mutation.thenRun(() -> reply.accept(sky.message("admin-warp-unpromoted", warp.listing().label())))
                    .whenComplete((v, error) -> {
                        if (error != null) sky.commands().done(sender, CompletableFuture.failedFuture(error));
                    });
        } else sky.commands().done(sender, mutation);
    }

    private Component inspect(Warp w) {
        var gate = w.access();
        long now = System.currentTimeMillis();
        return sky.message("addons.warp-inspect", w.id(), w.listing().label(), w.listing().category(), w.spot().world(),
                w.visits(), sky.formatMoney(w.listing().price()), plugin.state(gate.published()), plugin.state(gate.locked(now)),
                plugin.state(gate.whitelist()), plugin.state(gate.hasPassword()), Math.max(0, w.promoted() - now + 999) / 1000,
                w.listing().description());
    }

    private CompletableFuture<Void> moderate(Island island, Warp w, Admin op) {
        var store = plugin.requireStore();
        return switch (op) {
            case DELETE -> store.remove(w);
            case UNPUBLISH -> store.save(island, w.access(w.access().visible(false)));
            case UNSPONSOR -> store.save(island, w.promote(0));
            case CLEARMETA -> store.save(island, w.edit(new Warp.Listing(w.listing().label(), "", w.listing().price()), w.access()));
            case INFO -> throw new IllegalArgumentException(op.name());
        };
    }

    List<String> suggest(Player p, String input) {
        if (!sky.ready()) return List.of();
        String[] parts = input.split(" +", -1);
        int at = parts.length - 1;
        if (at == 0) {
            List<String> options = new ArrayList<>(ROOT);
            options.addAll(labels(p, parts[0]));
            return options;
        }
        String prefix = input.substring(0, input.length() - parts[at].length());
        var values = candidates(p, parts, at);
        return values.stream().map(prefix::concat).toList();
    }

    private List<String> candidates(Player p, String[] parts, int at) {
        Mode op = mode(parts[0]);
        if (op == null) return at == 1 ? owners(p, parts[0]) : List.of();
        if (at == 1) return first(p, op, parts[1]);
        if (at == 2) return op == Mode.GO ? owners(p, parts[1]) : second(p, op);
        if (at != 3) return List.of();
        return switch (op) {
            case FAV -> labels(p, parts[at]);
            case WHITELIST -> plugin.get(PlayerVisibilityService.class).visibleNames(p);
            default -> List.of();
        };
    }

    private List<String> owners(Player p, String label) {
        var actor = p.getUniqueId();
        return plugin.requireStore().byLabel(label).stream().filter(w -> plugin.requireTravel().visible(actor, w))
                .map(w -> sky.island(w.island())).filter(java.util.Objects::nonNull).map(plaza::ownerName).distinct().limit(30).toList();
    }

    private List<String> second(Player p, Mode op) {
        return switch (op) {
            case FAV -> plugin.get(PlayerVisibilityService.class).visibleNames(p);
            case ICON -> List.of("hand", "head:" + p.getName(), "ENDER_PEARL", "-");
            case SPONSOR -> plugin.config().sponsor().tiers().stream().map(WarpConfig.Tier::id).toList();
            case WHITELIST -> List.of("on", "off", "list", "add", "remove");
            case PUBLIC, LOCK -> SWITCH;
            case SET, CATEGORY -> categories();
            default -> List.of();
        };
    }

    private List<String> categories() { return List.copyOf(plugin.config().directory().categories().keySet()); }

    private List<String> first(Player p, Mode op, String token) {
        return switch (op) {
            case GO, STAR -> labels(p, token);
            case FAV -> List.of("toggle");
            case RANDOM -> categories();
            case CATEGORY, RENAME, DESC, PUBLIC, LOCK, COST, EDIT, ICON, PASSWORD, WHITELIST, DELETE, MOVE, SPONSOR -> {
                var names = new ArrayList<String>();
                if (op == Mode.CATEGORY) names.addAll(categories());
                var own = sky.member(p.getUniqueId());
                if (own != null) {
                    for (var w : plugin.requireStore().ofIsland(own.id())) names.add(w.listing().label());
                }
                yield names;
            }
            default -> List.of();
        };
    }

    private List<String> labels(Player p, String prefix) {
        UUID actor = p.getUniqueId();
        return plugin.requireStore().suggest(prefix, w -> plugin.requireTravel().visible(actor, w));
    }
}

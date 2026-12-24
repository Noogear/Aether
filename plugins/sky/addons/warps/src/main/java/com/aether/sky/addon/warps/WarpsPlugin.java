package com.aether.sky.addon.warps;

import com.aether.core.config.YamlLoader;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.common.SignBinding;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/** Connects the searchable warp plaza, private forms and verified signs to island travel. */
public final class WarpsPlugin extends AetherPlugin {
    static final String MANAGE = "sky_warps:manage";
    private enum Mode { LIST, CATEGORY, POPULAR, PRICE, FAVORITES, RANDOM, MANAGE, GO, STAR, NEW, EDIT, MOVE, PROMOTE, DELETE }
    private SkyService sky;
    private WarpStore store;
    private WarpTravel travel;
    private long promoCost, promoDuration;
    private int promotedSlots;
    private final java.util.Set<UUID> reserving = new java.util.HashSet<>();

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.permission(MANAGE, "manage");
        var config = getDataPath().resolve("config.yml");
        if (!Files.isRegularFile(config)) saveResource("config.yml", false);
        var yaml = YamlLoader.loadFile(config);
        promoCost = yaml.longValue("promotion-minor", 1000);
        promoDuration = Math.multiplyExact(60000, yaml.longValue("promotion-minutes", 1440));
        promotedSlots = Math.clamp(yaml.intValue("promoted-slots", 3), 0, 45);
        if (promoDuration <= 0 || promoCost < 0) throw new IllegalArgumentException("Invalid promotion settings");
        store = new WarpStore(sky);
        travel = new WarpTravel(this, sky, store, yaml.intValue("tax-ppm", 50000));
        var scope = ctx.scope();
        scope.own(sky.initialize("sky_warps", store::load));
        scope.own(sky.commands().player("warp", this::command));
        scope.own(sky.views().extension(this, "sky_warps:plaza", Material.ENDER_PEARL, "addons.warp", "warp"));
        for (String name : List.of("plaza", "waypoint", "travel")) scope.own(sky.views().register(this, name));
        scope.own(sky.views().submission("save_warp", this::save));
        scope.own(sky.views().submission("enter_warp", travel::submit));
        registerListener(store);
        registerListener(new WarpSigns(sky, store, get(SignBinding.class), new NamespacedKey(this, "warp")));
        AetherBrigadier.register(this, registrar -> registrar.register(Commands.literal("pwarp")
                .requires(AetherBrigadier.requirePlayerWithPermission("aethersky.use"))
                .executes(c -> open((Player) c.getSource().getSender(), ""))
                .then(Commands.argument("args", StringArgumentType.greedyString()).executes(c ->
                        open((Player) c.getSource().getSender(), StringArgumentType.getString(c, "args")))).build()));
    }

    private int open(Player player, String args) {
        sky.commands().run(player, "warp", args);
        return 1;
    }

    private void command(Player p, String args) {
        if (args.isBlank()) {
            sky.views().open(p, "plaza", Map.of());
            return;
        }
        String[] parts = args.split(" ", 2);
        var mode = Mode.valueOf(parts[0].toUpperCase(Locale.ROOT));
        String key = parts.length == 2 ? parts[1] : "";
        switch (mode) {
            case GO -> travel.offer(p, store.require(key));
            case STAR -> sky.commands().done(p, store.star(p.getUniqueId(), store.require(key).id()));
            case LIST, CATEGORY, POPULAR, PRICE, FAVORITES, RANDOM -> browse(p, mode, key);
            default -> manage(p, mode, key, args);
        }
    }

    private void browse(Player p, Mode mode, String query) {
        UUID actor = p.getUniqueId();
        Comparator<Warp> sort = switch (mode) {
            case POPULAR -> Comparator.comparingLong(Warp::visits).reversed();
            case PRICE -> Comparator.comparingLong(w -> w.listing().price());
            default -> Comparator.comparingLong(store::created).reversed();
        };
        var empty = com.aether.engine.ui.view.core.QueryFilterState.EMPTY;
        var filter = mode == Mode.CATEGORY ? empty.withCategory(query) : empty.withQuery(query.toLowerCase(Locale.ROOT));
        var items = store.entries.values().stream().filter(w -> travel.visible(actor, w))
                .filter(w -> mode != Mode.FAVORITES || store.favorite(actor, w.id()))
                .filter(w -> w.listing().matches(filter)).sorted(sort.thenComparing(Warp::id)).toList();
        if (items.isEmpty()) throw new SkyProblem("addons.empty");
        if (mode == Mode.RANDOM) {
            travel.offer(p, items.get(ThreadLocalRandom.current().nextInt(items.size())));
            return;
        }
        var result = new ArrayList<Entry>();
        long now = System.currentTimeMillis();
        var promoted = items.stream().filter(w -> w.promoted() > now).limit(promotedSlots).toList();
        for (Warp w : promoted) result.add(icon(p, w, true));
        for (Warp w : items) if (!promoted.contains(w)) result.add(icon(p, w, false));
        sky.views().list(p, sky.text(p, "addons.warp"), result);
    }

    private Entry icon(Player p, Warp w, boolean ad) {
        String name = ad ? sky.text(p, "addons.promoted", w.listing().label()) : w.listing().label();
        String lore = sky.text(p, "addons.warp-info", w.listing().category(), w.visits(), w.listing().price());
        return sky.views().button(ad ? Material.NETHER_STAR : Material.ENDER_PEARL, name, lore, () -> open(p, "go " + w.id()));
    }

    private void manage(Player p, Mode mode, String arg, String args) {
        Island island = sky.require(p, MANAGE);
        if (mode == Mode.MANAGE) {
            var entries = new ArrayList<Entry>();
            entries.add(sky.views().button(Material.COMPASS, sky.text(p, "addons.place"), "", () -> open(p, "new")));
            for (var w : store.entries.values()) {
                if (w.island().equals(island.id())) entries.add(sky.views().button(Material.MAP, w.listing().label(),
                        w.listing().category(), () -> open(p, "edit " + w.id())));
            }
            sky.views().list(p, sky.text(p, "addons.waypoints"), entries);
            return;
        }
        if (mode == Mode.NEW) {
            editor(p, null);
            return;
        }
        String[] fields = arg.split(" ");
        var w = owned(island, fields[0]);
        if (fields.length > 1) w.checkRevision(fields[1]);
        UUID actor = p.getUniqueId();
        switch (mode) {
            case EDIT -> editor(p, w);
            case DELETE -> {
                if (sky.commands().confirm(p, "warp delete " + w.id() + " " + w.revision(), args,
                        sky.text(p, "addons.remove-warp", w.listing().label()))) {
                    sky.commands().done(p, sky.exclusive(island, actor, MANAGE, () -> store.remove(w)));
                }
            }
            case MOVE -> {
                var next = w.move(IslandSpot.capture(sky, island, p));
                sky.commands().done(p, sky.exclusive(island, actor, MANAGE, () -> store.save(island, next)));
            }
            case PROMOTE -> promote(p, island, w, args);
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    private Warp owned(Island island, String id) {
        var w = store.require(id);
        if (!w.island().equals(island.id())) throw new SkyProblem("errors.denied", MANAGE);
        return w;
    }

    private void promote(Player p, Island island, Warp w, String args) {
        if (island.locked() || !w.access().allowed().isEmpty() || w.access().lockedUntil() > System.currentTimeMillis()) {
            throw new SkyProblem("addons.access");
        }
        if (!sky.commands().confirm(p, "warp promote " + w.id() + " " + w.revision(), args, sky.text(p, "addons.promote", w.listing().label(), promoCost))) return;
        long until = Math.addExact(Math.max(w.promoted(), System.currentTimeMillis()), promoDuration);
        var actor = p.getUniqueId();
        sky.commands().done(p, sky.exclusive(island, actor, MANAGE, () -> {
            reserve(w);
            return CompletableFuture.completedFuture(w).thenCompose(value ->
                    sky.spend(actor, island.id(), promoCost, "promote", () -> store.save(island, value.promote(until))))
                    .whenComplete((v, error) -> release(w.id()));
        }));
    }

    private synchronized void reserve(Warp w) {
        long now = System.currentTimeMillis();
        if (store.require(w.id().toString()).revision() != w.revision()) throw new SkyProblem("addons.stale");
        long active = store.entries.values().stream()
                .filter(entry -> entry.promoted() > now && !reserving.contains(entry.id()) && !w.id().equals(entry.id())).count();
        if (active + reserving.size() >= promotedSlots) throw new SkyProblem("addons.promo-full");
        reserving.add(w.id());
    }

    private synchronized void release(UUID id) {
        reserving.remove(id);
    }

    private void editor(Player p, @Nullable Warp w) {
        long minutes = w == null ? 0 : Math.max(0, (w.access().lockedUntil() - System.currentTimeMillis() + 59999) / 60000);
        sky.views().open(p, "waypoint", Map.of("id", w == null ? "new" : w.id().toString(),
                "label", w == null ? "" : w.listing().label(), "category", w == null ? sky.text(p, "addons.category") : w.listing().category(),
                "price", w == null ? "0" : String.valueOf(w.listing().price()), "allow", w == null ? "" : w.access().encode(),
                "minutes", String.valueOf(minutes), "version", w == null ? "0" : String.valueOf(w.revision()), "existing", String.valueOf(w != null)));
    }

    private void save(Player p, Map<String, String> args) {
        var island = sky.require(p, MANAGE);
        UUID actor = p.getUniqueId();
        var old = args.get("id").equals("new") ? null : owned(island, args.get("id"));
        if (old != null) old.checkRevision(args.get("version"));
        var spot = old == null ? IslandSpot.capture(sky, island, p) : old.spot();
        var listing = new Warp.Listing(args.get("name").strip(), args.get("category").strip(), Long.parseLong(args.get("price")));
        var allow = Warp.Access.parse(args.get("allow"));
        int minutes = Integer.parseInt(args.get("lock"));
        if (minutes < 0 || minutes > 525600) throw new SkyProblem("errors.invalid");
        long until = System.currentTimeMillis() + minutes * 60000L;
        String password = args.get("password");
        var hash = switch (password) {
            case "" -> CompletableFuture.completedFuture(old == null ? "" : old.access().hash());
            case "-" -> CompletableFuture.completedFuture("");
            default -> get(PasswordHash.class).hash(password);
        };
        sky.commands().done(p, hash.thenCompose(secret -> {
            var next = new Warp(old == null ? UUID.randomUUID() : old.id(), island.id(), spot, listing,
                    new Warp.Access(secret, allow, until), old == null ? 0 : old.promoted(),
                    old == null ? 1 : old.revision() + 1, old == null ? 0 : old.visits());
            return sky.exclusive(island, actor, MANAGE, () -> store.save(island, next));
        }));
    }
}

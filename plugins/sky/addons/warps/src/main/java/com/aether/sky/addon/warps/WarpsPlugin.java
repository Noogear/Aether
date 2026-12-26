package com.aether.sky.addon.warps;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.SignBinding;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/** Connects the visual warp plaza, player-friendly forms and verified signs to island travel. */
public final class WarpsPlugin extends AetherPlugin {
    static final String MANAGE = "sky_warps:manage";

    private enum Mode { LIST, FILTER, CATEGORY, POPULAR, PRICE, FAVORITES, RANDOM, MANAGE, GO, STAR, NEW, EDIT, ALLOW, MOVE, PROMOTE, DELETE }
    private record Config(int taxPpm, long promoCost, long promoMinutes, int promotedSlots) {
        long promoDurationMs() { return Math.multiplyExact(60_000L, promoMinutes); }
    }

    private static final YamlCodec<Config> CONFIG_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 999_999).optional("tax-ppm", 50_000),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("promotion-minor", 1000L),
            YamlCodec.longRange(1L, 525_600L).optional("promotion-minutes", 1440L),
            YamlCodec.intRange(0, 45).optional("promoted-slots", 3),
            Config::new
    );

    private SkyService sky;
    private ConfigHandle<Config> configHandle;
    private WarpEditors editors;
    private volatile @Nullable WarpStore store;
    private volatile @Nullable WarpTravel travel;
    private final Set<UUID> reserving = new HashSet<>();

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        editors = new WarpEditors(this, sky);
        sky.permission(MANAGE, "manage");
        configHandle = ConfigHandle.ofCodec("sky-warps", getDataPath().resolve("config.yml"), CONFIG_CODEC)
                .defaultResource(() -> getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .build();
        ctx.registerReloadable(configHandle);
        var scope = ctx.scope();
        scope.own(sky.registerReloadable(configHandle));
        registerListener(new PurgeListener());
        registerListener(new WarpSigns(sky, () -> store, get(SignBinding.class), new NamespacedKey(this, "warp")));
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", db -> attachDatabase(ctx, db)));
        scope.own(sky.commands().player("warp", this::command, this::suggestWarps));
        scope.own(sky.commands().admin("warp", this::adminWarp));
        scope.own(sky.views().extension(this, "sky_warps:plaza", Material.ENDER_PEARL, "addons.warp", "warp"));
        for (String name : List.of("plaza", "waypoint", "travel")) scope.own(sky.views().register(this, name));
        scope.own(sky.views().submission("save_warp", editors::save));
        scope.own(sky.views().submission("enter_warp", (p, args) -> requireTravel().submit(p, args)));
        scope.own(sky.registerMapPoiSource("sky_warps", this::mapPois));
        registerPwarp();
    }

    private java.util.concurrent.CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            var scope = ctx.scope();
            WarpStore created = scope.own(WarpStore.create(this, sky, db));
            store = created;
            var payouts = new WarpPayouts(sky, db, getSLF4JLogger());
            travel = new WarpTravel(this, sky, created, payouts, () -> configHandle.get().taxPpm());
            scope.own(scheduler().runAsyncRepeating(5000, 60000, payouts::retry));
            scope.own(db.registerTable("sky_warps", List.of(), session -> {
                created.load(session);
                payouts.checkInterrupted(session);
            }));
            scope.own(db.registerTable("sky_warp_favorites", List.of("sky_warps"), created::loadFavorites));
        });
    }

    private final class PurgeListener implements Listener {
        @EventHandler
        public void onChanged(SkyEvents.Changed event) {
            WarpStore s = store;
            if (s != null) s.purge(event);
        }
    }

    WarpStore requireStore() {
        WarpStore s = store;
        if (s == null) throw new SkyProblem("loading");
        return s;
    }

    WarpTravel requireTravel() {
        WarpTravel t = travel;
        if (t == null) throw new SkyProblem("loading");
        return t;
    }

    private List<SkyService.MapPoi> mapPois() {
        WarpStore s = store;
        if (s == null) return List.of();
        List<SkyService.MapPoi> out = new ArrayList<>();
        for (Warp w : s.entries.values()) {
            Island island = sky.island(w.island());
            if (island == null || island.locked() || w.access().hasPassword() || !w.access().allowed().isEmpty()) continue;
            var sp = w.spot();
            out.add(new SkyService.MapPoi(w.id().toString(), sp.world(), sp.x(), sp.y(), sp.z(),
                    w.listing().label(), w.listing().category()));
        }
        return out;
    }

    private void adminWarp(CommandSender sender, String args) {
        String[] parts = args.split(" +");
        if (parts.length < 2 || !"unpromote".equalsIgnoreCase(parts[0])) throw new SkyProblem("errors.invalid");
        WarpStore s = requireStore();
        Warp target = findAny(s, parts[1]);
        if (target == null) throw new SkyProblem("addons.ineligible");
        Island island = sky.island(target.island());
        if (island == null) throw new SkyProblem("errors.unknown");
        Warp updated = target.promote(0L);
        UUID actor = sender instanceof Player p ? p.getUniqueId() : island.owner();
        sky.exclusive(island, actor, MANAGE, () -> s.save(island, updated))
                .whenComplete((v, ex) -> {
                    Player viewer = sender instanceof Player p ? p : null;
                    if (ex != null) {
                        getSLF4JLogger().warn("Admin unpromote failed for {}", updated.id(), ex);
                        sender.sendMessage(sky.text(viewer, "errors.failed"));
                    } else {
                        sender.sendMessage(sky.text(viewer, "admin-warp-unpromoted", updated.listing().label()));
                    }
                });
    }

    private static @Nullable Warp findAny(WarpStore s, String key) {
        Warp byId = tryUuidLookup(s, key);
        if (byId != null) return byId;
        List<Warp> matches = s.byLabel(key);
        return matches.isEmpty() ? null : matches.getFirst();
    }

    private void registerPwarp() {
        var root = Commands.literal("pwarp")
                .requires(AetherBrigadier.requirePlayerWithPermission("aethersky.use"))
                .executes(c -> open((Player) c.getSource().getSender(), ""));
        for (String sub : List.of("list", "popular", "price", "favorites", "random", "manage", "new")) {
            root.then(Commands.literal(sub).executes(c -> open((Player) c.getSource().getSender(), sub)));
        }
        for (String sub : List.of("category", "go", "edit")) {
            root.then(Commands.literal(sub).then(Commands.argument("target", StringArgumentType.greedyString())
                    .suggests(AetherBrigadier.suggestStrings(ctx -> ctx.getSource().getSender() instanceof Player p
                            ? suggestFor(p, sub) : List.of()))
                    .executes(c -> open((Player) c.getSource().getSender(),
                            sub + " " + StringArgumentType.getString(c, "target")))));
        }
        AetherBrigadier.register(this, registrar -> registrar.register(root.build()));
    }

    private List<String> suggestFor(Player viewer, String sub) {
        WarpStore s = store;
        WarpTravel t = travel;
        if (s == null || t == null) return List.of();
        if ("category".equals(sub)) {
            return s.entries.values().stream().filter(w -> t.visible(viewer.getUniqueId(), w))
                    .map(w -> w.listing().category()).distinct().sorted().limit(30).toList();
        }
        if ("edit".equals(sub)) {
            Island own = sky.member(viewer.getUniqueId());
            if (own == null) return List.of();
            return s.ofIsland(own.id()).stream().map(w -> w.listing().label()).distinct().sorted().limit(30).toList();
        }
        return suggestWarps(viewer);
    }

    private List<String> suggestWarps(Player viewer) {
        WarpStore s = store;
        WarpTravel t = travel;
        if (s == null || t == null) return List.of();
        UUID actor = viewer.getUniqueId();
        return s.entries.values().stream().filter(w -> t.visible(actor, w))
                .map(w -> w.listing().label()).distinct().sorted().limit(30).toList();
    }

    int open(Player player, String args) {
        sky.commands().run(player, "warp", args);
        return 1;
    }

    private void command(Player p, String args) {
        if (args.isBlank()) {
            browse(p, Mode.LIST, "");
            return;
        }
        String[] parts = args.split(" ", 2);
        Mode mode;
        try {
            mode = Mode.valueOf(parts[0].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException notVerb) {
            Warp byLabel = findVisible(p.getUniqueId(), args.strip());
            if (byLabel != null) requireTravel().offer(p, byLabel);
            else browse(p, Mode.LIST, args.strip());
            return;
        }
        String key = parts.length == 2 ? parts[1].strip() : "";
        WarpStore s = requireStore();
        WarpTravel t = requireTravel();
        switch (mode) {
            case FILTER -> sky.views().open(p, "plaza", Map.of());
            case GO -> t.offer(p, requireVisible(p.getUniqueId(), s, t, key));
            case STAR -> sky.commands().done(p, s.star(p.getUniqueId(), requireVisible(p.getUniqueId(), s, t, key).id()));
            case LIST, CATEGORY, POPULAR, PRICE, FAVORITES, RANDOM -> browse(p, mode, key);
            default -> manage(p, mode, key);
        }
    }

    private static Warp requireVisible(UUID actor, WarpStore s, WarpTravel t, String key) {
        Warp byId = tryUuidLookup(s, key);
        if (byId != null) {
            if (t.visible(actor, byId)) return byId;
            throw new SkyProblem("addons.ineligible");
        }
        for (Warp w : s.byLabel(key)) {
            if (t.visible(actor, w)) return w;
        }
        throw new SkyProblem("addons.ineligible");
    }

    private @Nullable Warp findVisible(UUID actor, String label) {
        WarpStore s = requireStore();
        WarpTravel t = requireTravel();
        for (Warp w : s.byLabel(label)) {
            if (t.visible(actor, w)) return w;
        }
        return null;
    }

    private static @Nullable Warp tryUuidLookup(WarpStore s, String key) {
        try {
            return s.entries.get(UUID.fromString(key));
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }

    private void browse(Player p, Mode mode, String query) {
        WarpStore s = requireStore();
        WarpTravel t = requireTravel();
        if (mode == Mode.RANDOM) {
            Island own = sky.member(p.getUniqueId());
            List<Warp> items = filterWarps(p.getUniqueId(), own == null ? null : own.id(), s, t, mode, query);
            if (items.isEmpty()) throw new SkyProblem("addons.empty");
            t.offer(p, items.get(ThreadLocalRandom.current().nextInt(items.size())));
            return;
        }
        Island own = sky.member(p.getUniqueId());
        UUID ownId = own == null ? null : own.id();
        sky.views().list(p, sky.text(p, "addons.warp"), () -> {
            List<Warp> items = filterWarps(p.getUniqueId(), ownId, s, t, mode, query);
            var result = new ArrayList<Entry>();
            result.add(sky.views().button(Material.SPYGLASS, sky.text(p, "addons.warp"), "", () -> sky.views().open(p, "plaza", Map.of())));
            result.add(sky.views().button(Material.PAPER, sky.text(p, "addons.warp-tab-all"), "", () -> open(p, "list")));
            result.add(sky.views().button(Material.NETHER_STAR, sky.text(p, "addons.warp-tab-popular"), "", () -> open(p, "popular")));
            result.add(sky.views().button(Material.GOLD_INGOT, sky.text(p, "addons.warp-tab-fav"), "", () -> open(p, "favorites")));
            result.add(sky.views().button(Material.COMPASS, sky.text(p, "addons.waypoints"), "", () -> open(p, "manage")));
            appendWarpEntries(p, result, items);
            return result;
        }, own == null ? null : own.id());
    }

    private static List<Warp> filterWarps(UUID actor, @Nullable UUID ownIslandId, WarpStore s, WarpTravel t, Mode mode, String query) {
        var empty = QueryFilterState.EMPTY;
        var filter = mode == Mode.CATEGORY ? empty.withCategory(query) : empty.withQuery(query.toLowerCase(Locale.ROOT));
        Set<UUID> favs = mode == Mode.FAVORITES ? s.favoritesOf(actor) : null;
        if (favs != null && favs.isEmpty()) return List.of();
        long now = System.currentTimeMillis();
        var items = new ArrayList<Warp>();
        for (Warp w : s.sortedSnapshot(mode.name())) {
            if (favs != null && !favs.contains(w.id())) continue;
            if (!t.visible(actor, ownIslandId, now, w)) continue;
            if (w.listing().matches(filter)) items.add(w);
        }
        return items;
    }

    private void appendWarpEntries(Player p, List<Entry> result, List<Warp> items) {
        if (items.isEmpty()) {
            result.add(sky.views().button(Material.BARRIER, sky.text(p, "addons.empty"), "", () -> sky.views().open(p, "plaza", Map.of())));
            return;
        }
        long now = System.currentTimeMillis();
        int promoCap = configHandle.get().promotedSlots();
        List<Warp> promoted = new ArrayList<>(Math.min(promoCap, items.size()));
        List<Warp> regular = new ArrayList<>(items.size());
        for (Warp w : items) {
            if (w.promoted() > now && promoted.size() < promoCap) promoted.add(w);
            else regular.add(w);
        }
        for (Warp w : promoted) result.add(icon(p, w, true));
        for (Warp w : regular) result.add(icon(p, w, false));
    }

    private Entry icon(Player p, Warp w, boolean ad) {
        String name = ad ? sky.text(p, "addons.promoted", w.listing().label()) : w.listing().label();
        String fee = w.listing().price() == 0L ? sky.text(p, "menus.free") : sky.formatMoney(w.listing().price());
        return sky.views().button(ad ? Material.NETHER_STAR : Material.ENDER_PEARL, name,
                sky.text(p, "addons.warp-info", w.listing().category(), w.visits(), fee), () -> open(p, "go " + w.id()));
    }

    private void manage(Player p, Mode mode, String arg) {
        Island island = sky.require(p, MANAGE);
        WarpStore s = requireStore();
        if (mode == Mode.MANAGE) {
            sky.views().list(p, sky.text(p, "addons.waypoints"), () -> {
                var entries = new ArrayList<Entry>();
                entries.add(sky.views().button(Material.COMPASS, sky.text(p, "addons.place"), "", () -> open(p, "new")));
                for (Warp w : s.ofIsland(island.id())) {
                    entries.add(sky.views().button(Material.MAP, w.listing().label(),
                            w.listing().category(), () -> open(p, "edit " + w.id())));
                }
                return entries;
            }, island.id());
            return;
        }
        if (mode == Mode.NEW) {
            editors.editor(p, null);
            return;
        }
        String[] fields = arg.split(" +");
        Warp w = owned(island, fields[0]);
        if (mode == Mode.ALLOW) {
            editors.allowPicker(p, island, w, fields.length > 1 ? fields[1] : null);
            return;
        }
        if (fields.length > 1) w.checkRevision(fields[1]);
        UUID actor = p.getUniqueId();
        switch (mode) {
            case EDIT -> editors.editor(p, w);
            case DELETE -> sky.commands().confirm(p, sky.text(p, "addons.remove-warp", w.listing().label()), w.listing().category(),
                    () -> sky.commands().done(p, sky.exclusive(island, actor, MANAGE, () -> s.remove(w))));
            case MOVE -> {
                var next = w.move(IslandSpot.capture(sky, island, p));
                sky.commands().done(p, sky.exclusive(island, actor, MANAGE, () -> s.save(island, next)));
            }
            case PROMOTE -> promote(p, island, w);
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    Warp owned(Island island, String key) {
        WarpStore s = requireStore();
        Warp w = tryUuidLookup(s, key);
        if (w == null) {
            for (Warp candidate : s.ofIsland(island.id())) {
                if (candidate.listing().label().equalsIgnoreCase(key)) {
                    w = candidate;
                    break;
                }
            }
        }
        if (w == null) throw new SkyProblem("addons.ineligible");
        if (!w.island().equals(island.id())) throw new SkyProblem("errors.denied", MANAGE);
        return w;
    }

    private void promote(Player p, Island island, Warp w) {
        if (island.locked() || !w.access().allowed().isEmpty() || w.access().hasPassword()
                || w.access().lockedUntil() > System.currentTimeMillis()) {
            throw new SkyProblem("addons.access");
        }
        WarpStore s = requireStore();
        Config cfg = configHandle.get();
        String title = sky.text(p, "addons.promote", w.listing().label(), sky.formatMoney(cfg.promoCost()));
        UUID actor = p.getUniqueId();
        sky.commands().confirm(p, title, w.listing().label(), () -> {
            long until = Math.addExact(Math.max(w.promoted(), System.currentTimeMillis()), cfg.promoDurationMs());
            sky.commands().done(p, sky.exclusive(island, actor, MANAGE, () -> {
                reserve(w, cfg.promotedSlots());
                return CompletableFuture.completedFuture(w)
                        .thenCompose(value -> s.save(island, value.promote(until),
                                update -> sky.purchase(actor, island, cfg.promoCost(), "promote", update)))
                        .whenComplete((v, error) -> release(w.id()));
            }));
        });
    }

    private synchronized void reserve(Warp w, int slots) {
        WarpStore s = requireStore();
        long now = System.currentTimeMillis();
        if (s.require(w.id()).revision() != w.revision()) throw new SkyProblem("addons.stale");
        long active = s.entries.values().stream()
                .filter(entry -> entry.promoted() > now && !reserving.contains(entry.id()) && !w.id().equals(entry.id())).count();
        if (active + reserving.size() >= slots) throw new SkyProblem("addons.promo-full");
        if (!reserving.add(w.id())) throw new SkyProblem("addons.stale");
    }

    private synchronized void release(UUID id) { reserving.remove(id); }
}

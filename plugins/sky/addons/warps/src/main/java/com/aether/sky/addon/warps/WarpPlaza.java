package com.aether.sky.addon.warps;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PageResult;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Filters immutable sort snapshots off-region and renders only the current page on the player thread. */
final class WarpPlaza implements SessionListener {
    private record Owner(UUID id, String name, String lower) {
        Owner(UUID id, String name) { this(id, name, name.toLowerCase(Locale.ROOT)); }
    }
    private record Query(UUID actor, WarpCommands.Mode mode, String raw, String defaultName, QueryFilterState filter) {}
    private static final int TABS = 6;
    private final WarpsPlugin plugin;
    private final SkyService sky;
    private final SessionRegistry sessions;
    private final PlayerVisibilityService visibility;
    private final Map<UUID, Owner> owners = new ConcurrentHashMap<>();
    private volatile SharedDatabaseRegistry.@Nullable Handle db;

    WarpPlaza(WarpsPlugin plugin, SkyService sky) {
        this.plugin = plugin;
        this.sky = sky;
        sessions = plugin.get(SessionRegistry.class);
        visibility = plugin.get(PlayerVisibilityService.class);
    }

    void loadOwners(SharedDatabaseRegistry.Handle db, SqlSession s) {
        this.db = db;
        owners.clear();
        s.forEachRow("SELECT DISTINCT w.island_id,i.owner_uuid,p.last_name FROM " + db.table("sky_warps")
                + " w JOIN " + db.table("sky_islands") + " i ON w.island_id=i.id JOIN "
                + db.table("sky_players") + " p ON p.player_uuid=i.owner_uuid WHERE p.last_name<>''", SqlSession.ParamBinder.NONE,
                row -> owners.put(UUID.fromString(row.getString(1)), new Owner(UUID.fromString(row.getString(2)), row.getString(3))));
    }

    @Override public void onJoin(AetherSession session, Player player) {
        var island = sky.member(session.playerId());
        if (island != null && island.owner().equals(session.playerId())) {
            var current = db;
            if (current != null && plugin.requireStore().count(island.id()) > 0) {
                owners.put(island.id(), new Owner(session.playerId(), player.getName()));
            }
        }
    }

    void changed(SkyEvents.Changed event) {
        switch (event.kind()) {
            case PURGE, RESET -> owners.remove(event.island().id());
            case TRANSFER, RESTORE -> remember(event.island().id());
            default -> { }
        }
    }

    void remember(UUID id) {
        var island = sky.island(id);
        if (island == null || plugin.requireStore().count(id) == 0) {
            owners.remove(id);
            return;
        }
        var old = owners.get(id);
        if (old != null && old.id.equals(island.owner())) return;
        if (old != null) owners.remove(id, old);
        String cached = sky.playerName(island.owner());
        if (cached != null) {
            owners.put(id, new Owner(island.owner(), cached));
            return;
        }
        loadOwner(island);
    }

    private void loadOwner(Island island) {
        var source = db;
        if (source == null) return;
        UUID id = island.id();
        source.pool().readAsync(s -> s.queryOne("SELECT last_name FROM " + source.table("sky_players") + " WHERE player_uuid=?",
                p -> p.setString(1, island.owner().toString()), r -> r.getString(1))).whenComplete((name, error) -> {
            if (error != null) plugin.getSLF4JLogger().warn("Cannot load warp owner {}", island.owner(), error);
            if (name != null && !name.isBlank()) owners.compute(id, (key, existing) -> {
                var current = sky.island(id);
                if (current == null || !island.owner().equals(current.owner()) || plugin.requireStore().count(id) == 0) return existing;
                if (existing != null && existing.id.equals(current.owner())) return existing;
                return new Owner(island.owner(), name);
            });
        });
    }

    String ownerName(Island island) {
        var profile = owners.get(island.id());
        if (profile != null && profile.id.equals(island.owner())) return profile.name;
        return Objects.toString(sky.playerName(island.owner()), island.owner().toString());
    }

    void browse(Player player, WarpCommands.Mode mode, String raw) {
        UUID actor = player.getUniqueId();
        var filter = mode == WarpCommands.Mode.CATEGORY ? QueryFilterState.EMPTY.withCategory(raw)
                : QueryFilterState.EMPTY.withQuery(raw.toLowerCase(Locale.ROOT));
        var query = new Query(actor, mode, raw, sky.text(player, "addons.category"), filter);
        Island own = sky.member(actor);
        // A page turn does not re-sort saved warps or scan every island. Authorization is live at render and use.
        var pages = CompletableFuture.supplyAsync(() -> select(query), plugin.scheduler()::runAsync);
        var source = ViewDataSource.async((context, offset, limit) -> pages.thenCompose(index ->
                plugin.scheduler().supplyOnEntity(player, () -> render(player, query, index, offset, limit))));
        sky.views().list(player, sky.text(player, "addons.warp"), source, own == null ? null : own.id());
    }

    private boolean matches(Query q, Warp w, @Nullable UUID own, long now, WarpTravel travel, WarpStore store) {
        if (q.mode == WarpCommands.Mode.FAV && !store.favorite(q.actor, w.id())) return false;
        if (!travel.visible(q.actor, own, now, w)) return false;
        if (w.listing().matches(q.filter, q.defaultName)) return true;
        if (!q.filter.hasQuery()) return false;
        var owner = owners.get(w.island());
        if (owner == null || !q.filter.matchesLower(owner.lower)) return false;
        var island = sky.island(w.island());
        return island != null && owner.id.equals(island.owner());
    }

    private WarpPages select(Query q) {
        var store = plugin.requireStore();
        var travel = plugin.requireTravel();
        var mine = sky.member(q.actor);
        UUID own = mine == null ? null : mine.id();
        long now = System.currentTimeMillis();
        var cfg = plugin.config().sponsor();
        var featured = featured(q, own, now, store, travel);
        return new WarpPages(store.order(q.mode, q.actor), featured, cfg.deduplicate(), id -> {
            var w = store.entries.get(id);
            return w != null && matches(q, w, own, now, travel, store);
        });
    }

    private List<UUID> featured(Query q, @Nullable UUID own, long now, WarpStore store, WarpTravel travel) {
        List<UUID> featured = new ArrayList<>();
        // A lower limit after reload blocks new sales but never truncates already paid time.
        for (UUID id : store.sponsors.advertised(now)) {
            var w = store.entries.get(id);
            if (w != null && store.publiclyOpen(w, now) && matches(q, w, own, now, travel, store)) featured.add(id);
        }
        return featured;
    }

    private PageResult render(Player p, Query query, WarpPages index, int offset, int limit) {
        List<Entry> items = new ArrayList<>(limit);
        int ads = index.featured().size();
        int header = ads + TABS;
        int count = header + index.count();
        int total = Math.max(TABS + 1, count);
        for (int i = offset; i < header && items.size() < limit; i++) {
            if (i < ads) items.add(icon(p, query, index.featured().get(i), true));
            else items.add(tab(p, i - ads));
        }
        if (count == TABS && offset <= TABS && items.size() < limit) items.add(empty(p));
        for (UUID id : index.slice(Math.max(0, offset - header), limit - items.size())) {
            items.add(icon(p, query, id, false));
        }
        return new PageResult(items, total, total);
    }

    private Entry tab(Player p, int index) {
        return switch (index) {
            case 0 -> tab(p, Material.SPYGLASS, "addons.warp", "filter");
            case 1 -> tab(p, Material.PAPER, "addons.warp-tab-all", "list");
            case 2 -> tab(p, Material.NETHER_STAR, "addons.warp-tab-popular", "popular");
            case 3 -> tab(p, Material.GOLD_INGOT, "addons.warp-tab-fav", "fav");
            case 4 -> tab(p, Material.CHEST, "addons.warp-categories", "categories");
            case 5 -> tab(p, Material.COMPASS, "addons.waypoints", "my");
            default -> throw new IllegalArgumentException("Unknown tab");
        };
    }

    private Entry tab(Player p, Material icon, String label, String command) {
        return sky.views().button(icon, sky.text(p, label), "", () -> plugin.open(p, command));
    }

    private Entry empty(Player p) { return tab(p, Material.BARRIER, "addons.empty", "filter"); }

    private Entry icon(Player p, Query query, UUID id, boolean ad) {
        WarpStore store = plugin.requireStore();
        Warp w = store.entries.get(id);
        var mine = sky.member(query.actor);
        long now = System.currentTimeMillis();
        if (w == null || !matches(query, w, mine == null ? null : mine.id(), now, plugin.requireTravel(), store)) return empty(p);
        if (ad && (w.promoted() <= now || !store.publiclyOpen(w, now))) return empty(p);
        var island = sky.island(w.island());
        if (island == null) return empty(p);
        var name = ad ? sky.message("addons.promoted", w.listing().label()) : Component.text(w.listing().label());
        var item = plugin.icons.build(p, w.listing(), plugin.config().directory())
                .name(name).lore(lore(p, island, w, query, ad)).build();
        return Entry.extension(item, click -> {
            if (click.action() == MenuClick.Action.RIGHT || click.action() == MenuClick.Action.SHIFT_RIGHT) {
                var current = store.require(id);
                if (!plugin.requireTravel().visible(query.actor, current)) return;
                plugin.after(p, store.star(query.actor, id), ignored -> browse(p, query.mode, query.raw));
            } else plugin.open(p, "go " + id);
        });
    }

    private List<Component> lore(Player p, Island island, Warp w, Query q, boolean ad) {
        var cfg = plugin.config();
        boolean online = sessions.onlinePlayer(island.owner()) != null && visibility.canSeeAsync(q.actor, island.owner())
                && visibility.isPubliclyVisibleAsync(island.owner());
        var store = plugin.requireStore();
        var access = w.access();
        long now = System.currentTimeMillis();
        boolean locked = access.locked(now) || sky.locked(w.island(), w.spot().world());
        String fee = !cfg.visit().enabled() || w.listing().price() == 0 ? sky.text(p, "menus.free") : sky.formatMoney(w.listing().price());
        String details = w.listing().description();
        return List.of(sky.message("addons.warp-owner", ownerName(island), sky.message(online ? "addons.warp-online" : "addons.warp-offline")),
                sky.message("addons.warp-info", w.listing().category(q.defaultName), w.visits(), fee),
                sky.message("addons.warp-fans", store.favorites(w.id())),
                details.isBlank() ? sky.message("addons.warp-no-desc") : SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, details),
                sky.message("addons.warp-badges", plugin.state(cfg.directory().published() && access.published()),
                        plugin.state(locked), plugin.state(access.whitelist()), plugin.state(access.hasPassword())),
                ad ? sky.message("addons.warp-remaining", Math.max(0L, w.promoted() - now + 999L) / 1000)
                        : sky.message("addons.warp-click"),
                sky.message(store.favorite(q.actor, w.id()) ? "addons.warp-unstar" : "addons.warp-star"));
    }
}

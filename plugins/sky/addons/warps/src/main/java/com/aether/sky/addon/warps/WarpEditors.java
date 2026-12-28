package com.aether.sky.addon.warps;

import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.addon.warps.WarpCommands.Mode;
import com.aether.sky.api.ActionHintRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/** Editing surfaces share the same mutation and authorization path as commands. */
final class WarpEditors {
    private final WarpsPlugin plugin;
    private final SkyService sky;
    private final WarpChanges changes;

    WarpEditors(WarpsPlugin plugin, SkyService sky) {
        this.plugin = plugin;
        this.sky = sky;
        this.changes = new WarpChanges(plugin, sky);
    }

    void manage(Player p, Mode mode, String arg) {
        Island island = sky.require(p, "");
        String[] fields = arg.split(" +", 2);
        switch (mode) {
            case MY -> openManageList(p, island);
            case NEW -> {
                sky.require(p, WarpsPlugin.MANAGE);
                editor(p, null, arg);
            }
            case SET -> changes.set(p, island, fields);
            default -> edit(p, island, mode, fields);
        }
    }

    private Warp target(Player p, Island island, String name) {
        Warp warp = plugin.owned(island, name);
        if (!sky.allowed(island.id(), warp.spot().world(), p.getUniqueId(), WarpsPlugin.MANAGE)) {
            throw new SkyProblem("errors.denied", WarpsPlugin.MANAGE);
        }
        return warp;
    }

    private void edit(Player p, Island island, Mode mode, String[] fields) {
        Warp warp = target(p, island, fields[0]);
        String value = fields.length == 2 ? fields[1] : "";
        if (fields.length == 2 && (mode == Mode.MOVE || mode == Mode.DELETE)) warp.checkRevision(value);
        switch (mode) {
            case EDIT -> editor(p, warp, warp.listing().category());
            case DELETE -> changes.delete(p, island, warp);
            case SPONSOR -> sponsor(p, island, warp, value);
            case ALLOW -> {
                if (value.isEmpty()) allowPicker(p, island, warp);
                else toggleAllowed(p, island, warp, value);
            }
            default -> changes.update(p, island, warp, mode, value);
        }
    }

    private void openManageList(Player p, Island island) {
        WarpStore s = plugin.requireStore();
        UUID actor = p.getUniqueId();
        boolean canPlaceHere = sky.allowed(island.id(), p.getWorld(), actor, WarpsPlugin.MANAGE);
        boolean hasManageable = canPlaceHere || s.ofIsland(island.id()).stream()
                .anyMatch(w -> sky.allowed(island.id(), w.spot().world(), actor, WarpsPlugin.MANAGE));
        if (!hasManageable) throw new SkyProblem("errors.denied", WarpsPlugin.MANAGE);
        var source = ViewDataSource.syncSliced((ctx, offset, limit) -> {
            var rights = new HashMap<String, Boolean>();
            var hint = sky.hints().preview(ActionHintRegistry.SET_WARP, p, island);
            var warps = s.ofIsland(island.id());
            if (!warps.isEmpty()) warps.removeIf(w -> !rights.computeIfAbsent(w.spot().world(), world ->
                    sky.allowed(island.id(), world, actor, WarpsPlugin.MANAGE)));
            return ViewDataSource.mapPage(warps, offset, limit, !hint.eligible() ? null : () ->
                    sky.views().button(Material.COMPASS, sky.text(p, "addons.place"),
                            sky.text(p, "menus.cost", sky.formatMoney(hint.costMinor())), () -> plugin.open(p, "new")),
                    w -> sky.views().button(Material.MAP, w.listing().label(),
                            w.listing().category(sky.text(p, "addons.category")), () -> plugin.open(p, "edit " + w.id())));
        });
        sky.views().list(p, sky.text(p, "addons.waypoints"), source, island.id());
    }

    void categories(Player p, String target) {
        var rules = plugin.config().directory();
        Warp old = target.isEmpty() || target.equals("new") ? null : target(p, sky.require(p, ""), target);
        var categories = List.copyOf(rules.categories().entrySet());
        var source = ViewDataSource.syncSliced((ctx, offset, limit) -> ViewDataSource.mapPage(categories, offset, limit,
                () -> sky.views().button(Material.ENDER_PEARL, sky.text(p, "addons.category"), "", () -> category(p, target, old, "")),
                entry -> sky.views().button(entry.getValue(), entry.getKey(), "", () -> category(p, target, old, entry.getKey()))));
        sky.views().list(p, sky.text(p, "addons.warp-categories"), source, old == null ? null : old.island());
    }

    private void category(Player p, String target, @Nullable Warp old, String id) {
        if (target.isEmpty()) {
            plugin.open(p, "category " + (id.isEmpty() ? sky.text(p, "addons.category") : id));
        } else editor(p, old, id);
    }

    private void sponsor(Player p, Island island, Warp warp, String value) {
        var cfg = plugin.config().sponsor();
        if (!value.isEmpty()) {
            changes.sponsor(p, island, warp, cfg.tier(value));
            return;
        }
        if (cfg.slots() == 0) throw new SkyProblem("addons.promo-full");
        var source = ViewDataSource.syncSliced((ctx, offset, limit) -> {
            var booked = plugin.requireStore().sponsors;
            long wait = booked.earliestWaitSeconds(warp.id(), cfg.slots(), System.currentTimeMillis());
            String status = wait > 0 ? sky.text(p, "addons.warp-sponsor-wait", wait) : "";
            return ViewDataSource.mapPage(cfg.tiers(), offset, limit, tier -> {
                String title = sky.text(p, "addons.warp-tier", tier.id(), tier.hours(), sky.formatMoney(tier.cost()));
                return sky.views().button(Material.NETHER_STAR, title, status, () ->
                        plugin.open(p, "sponsor " + warp.id() + " " + tier.id()));
            });
        });
        sky.views().list(p, sky.text(p, "addons.warp-sponsor"), source, island.id());
    }

    private void editor(Player p, @Nullable Warp w, String category) {
        var gate = w == null ? Warp.Access.PUBLIC.visible(plugin.config().directory().published()) : w.access();
        long minutes = Math.max(0, (gate.lockedUntil() - System.currentTimeMillis() + 59_999) / 60_000);
        var args = new HashMap<String, String>();
        args.put("id", w == null ? "new" : w.id().toString());
        args.put("label", w == null ? "" : w.listing().label());
        args.put("category", category);
        args.put("desc", w == null ? "" : w.listing().description());
        args.put("icon", w == null ? "" : w.listing().icon());
        args.put("price", w == null ? "0" : sky.formatPlainMoney(w.listing().price()));
        args.put("allow", changes.names(gate.allowed()));
        args.put("minutes", Long.toString(minutes));
        args.put("public", Boolean.toString(gate.published()));
        args.put("whitelist", Boolean.toString(gate.whitelist()));
        args.put("locked", Boolean.toString(gate.locked()));
        args.put("version", w == null ? "0" : Long.toString(w.revision()));
        args.put("existing", Boolean.toString(w != null));
        sky.views().open(p, "waypoint", args);
    }

    private void toggleAllowed(Player p, Island island, Warp warp, String value) {
        String[] parts = value.split(" +", 2);
        if (parts.length != 2) throw new SkyProblem("errors.invalid");
        warp.checkRevision(parts[0]);
        UUID player;
        try {
            player = UUID.fromString(parts[1]);
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
        var gate = warp.access();
        var next = warp.access(gate.allow(player, !gate.allowed().contains(player)));
        changes.submit(p, island, warp, next);
    }

    private void allowPicker(Player p, Island island, Warp w) {
        var visible = plugin.get(PlayerVisibilityService.class);
        var source = ViewDataSource.syncSliced((ctx, offset, limit) -> {
            var latest = target(p, island, w.id().toString());
            return ViewDataSource.mapPage(visible.visiblePlayers(p).toList(), offset, limit,
                    () -> sky.views().button(Material.ARROW, sky.text(p, "addons.warp-edit-allow"), latest.listing().label(),
                            () -> plugin.open(p, "edit " + w.id())),
                    online -> {
                        UUID id = online.getUniqueId();
                        boolean active = latest.access().allowed().contains(id);
                        String state = sky.text(p, active ? "addons.warp-allow-on" : "addons.warp-allow-off");
                        return sky.views().button(active ? Material.LIME_DYE : Material.GRAY_DYE, online.getName(), state,
                                () -> plugin.open(p, "allow " + latest.id() + " " + latest.revision() + " " + id));
                    });
        });
        sky.views().list(p, sky.text(p, "addons.warp-allow-title", w.listing().label()), source, island.id());
    }

    void save(Player p, Map<String, String> args) {
        var cfg = plugin.config();
        Island island = sky.require(p, "");
        String id = args.getOrDefault("id", "new");
        Warp old = "new".equals(id) ? null : target(p, island, id);
        if (old != null) old.checkRevision(args.get("version"));
        IslandSpot spot = old == null ? IslandSpot.capture(sky, island, p) : old.spot();
        var listing = formListing(p, args, old, cfg);
        String minutes = args.getOrDefault("lock", "0");
        long until = old != null && minutes.equals(args.get("original_minutes"))
                ? old.access().lockedUntil() : WarpChanges.deadline(minutes);
        var hash = changes.password(old, args.getOrDefault("password", ""));
        var allowed = resolveAllowList(args.getOrDefault("allow", ""));
        var gate = hash.thenCombine(allowed, (secret, ids) -> new Warp.Access(secret, ids, until,
                WarpChanges.toggle(args.getOrDefault("public", "false")),
                WarpChanges.toggle(args.getOrDefault("whitelist", "false")),
                WarpChanges.toggle(args.getOrDefault("locked", "false"))));
        plugin.after(p, gate, access -> {
            if (cfg != plugin.config()) throw new SkyProblem("addons.stale");
            if (old == null) changes.create(p, island, spot, listing, access);
            else changes.submit(p, island, old, old.edit(listing, access));
        });
    }

    private Warp.Listing formListing(Player p, Map<String, String> args, @Nullable Warp old, WarpConfig cfg) {
        String name = args.getOrDefault("name", "").strip();
        String raw = args.getOrDefault("price", "").strip();
        String category = cfg.directory().category(args.getOrDefault("category", ""));
        String desc = Warp.Listing.checkedDescription(args.getOrDefault("desc", ""), cfg.directory().descriptionLength());
        String icon = args.getOrDefault("icon", "");
        if (old == null || !icon.equals(old.listing().icon())) icon = plugin.icons.checked(p, icon, cfg.directory());
        long price = raw.isEmpty() ? 0 : sky.parseMoney(raw);
        return new Warp.Listing(name, category, cfg.visit().checked(price), desc, icon);
    }

    private CompletableFuture<Set<UUID>> resolveAllowList(String raw) {
        if (raw.isBlank()) return CompletableFuture.completedFuture(Set.of());
        List<String> names = new ArrayList<>();
        for (String token : raw.split(",")) {
            String name = token.strip();
            if (!name.isEmpty()) names.add(name);
        }
        if (names.size() > Warp.Access.MAX_ALLOWED) throw new SkyProblem("errors.limit");
        List<CompletableFuture<UUID>> lookups = new ArrayList<>(names.size());
        for (String name : names) lookups.add(sky.resolvePlayerId(name));
        return CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new))
                .thenApply(v -> lookups.stream().map(CompletableFuture::resultNow).collect(Collectors.toUnmodifiableSet()));
    }
}

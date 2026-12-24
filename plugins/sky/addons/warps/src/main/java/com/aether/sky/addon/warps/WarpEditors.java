package com.aether.sky.addon.warps;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Form editing, online-player whitelist selection, and persistence helpers for warps. */
final class WarpEditors {
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final WarpsPlugin plugin;
    private final SkyService sky;

    WarpEditors(WarpsPlugin plugin, SkyService sky) {
        this.plugin = plugin;
        this.sky = sky;
    }

    void editor(Player p, @Nullable Warp w) {
        long minutes = w == null ? 0 : Math.max(0, (w.access().lockedUntil() - System.currentTimeMillis() + 59_999) / 60_000);
        String allowNames = w == null ? "" : w.access().allowed().stream()
                .map(id -> {
                    String n = sky.playerName(id);
                    return n != null && !n.isBlank() ? n : id.toString();
                }).sorted().collect(Collectors.joining(", "));
        sky.views().open(p, "waypoint", Map.of(
                "id", w == null ? "new" : w.id().toString(),
                "label", w == null ? "" : w.listing().label(),
                "category", w == null ? sky.text(p, "addons.category") : w.listing().category(),
                "price", w == null ? "0" : sky.formatPlainMoney(w.listing().price()),
                "allow", allowNames,
                "minutes", String.valueOf(minutes),
                "version", w == null ? "0" : String.valueOf(w.revision()),
                "existing", String.valueOf(w != null)
        ));
    }

    void allowPicker(Player p, Island island, Warp warp, @Nullable String toggleUuid) {
        if (toggleUuid != null && !toggleUuid.isBlank()) {
            UUID target;
            try {
                target = UUID.fromString(toggleUuid);
            } catch (IllegalArgumentException ex) {
                throw new SkyProblem("errors.invalid");
            }
            toggleAllow(p, island, warp, target);
            return;
        }
        UUID warpId = warp.id();
        sky.views().list(p, sky.text(p, "addons.warp-allow-title", warp.listing().label()),
                () -> buildAllowEntries(p, warpId), island.id());
    }

    private List<Entry> buildAllowEntries(Player p, UUID warpId) {
        Warp latest = plugin.requireStore().entries.get(warpId);
        if (latest == null) return List.of();
        Set<UUID> allowed = latest.access().allowed();
        var visible = plugin.get(PlayerVisibilityService.class);
        List<Entry> entries = new ArrayList<>();
        entries.add(sky.views().button(Material.ARROW, sky.text(p, "addons.waypoints"), latest.listing().label(),
                () -> editor(p, latest)));
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!visible.canSee(p, online)) continue;
            UUID id = online.getUniqueId();
            boolean active = allowed.contains(id);
            String state = sky.text(p, active ? "addons.warp-allow-on" : "addons.warp-allow-off");
            entries.add(sky.views().button(active ? Material.LIME_DYE : Material.GRAY_DYE,
                    online.getName(), state, () -> plugin.open(p, "allow " + latest.id() + " " + id)));
        }
        return entries;
    }

    private void toggleAllow(Player p, Island island, Warp warp, UUID target) {
        Set<UUID> nextAllowed = new HashSet<>(warp.access().allowed());
        if (!nextAllowed.remove(target)) {
            if (nextAllowed.size() >= Warp.Access.MAX_ALLOWED) throw new SkyProblem("errors.limit");
            nextAllowed.add(target);
        }
        Warp next = new Warp(warp.id(), warp.island(), warp.spot(), warp.listing(),
                new Warp.Access(warp.access().hash(), Set.copyOf(nextAllowed), warp.access().lockedUntil()),
                warp.promoted(), warp.revision() + 1, warp.visits(), warp.createdAtMs());
        WarpStore store = plugin.requireStore();
        Registration guard = plugin.get(ViewNavHub.class).beginAsyncTransition(p.getUniqueId());
        sky.commands().done(p, sky.exclusive(island, p.getUniqueId(), WarpsPlugin.MANAGE,
                () -> store.save(island, next)).whenComplete((v, ex) -> {
            if (ex != null) {
                guard.close();
                return;
            }
            plugin.scheduler().runOnEntity(p, () -> {
                try {
                    allowPicker(p, island, next, null);
                } finally {
                    guard.close();
                }
            }, guard::close);
        }));
    }

    void save(Player p, Map<String, String> args) {
        Island island = sky.require(p, WarpsPlugin.MANAGE);
        UUID actor = p.getUniqueId();
        WarpStore store = plugin.requireStore();
        String id = args.getOrDefault("id", "new");
        Warp old = "new".equals(id) ? null : plugin.owned(island, id);
        if (old != null) old.checkRevision(args.get("version"));
        IslandSpot spot = old == null ? IslandSpot.capture(sky, island, p) : old.spot();
        var listing = new Warp.Listing(args.getOrDefault("name", "").strip(),
                args.getOrDefault("category", "").strip(), parsePrice(args.getOrDefault("price", "0")));
        long until = System.currentTimeMillis() + parseLockMinutes(args.getOrDefault("lock", "0")) * 60_000L;
        CompletableFuture<String> hash = resolvePasswordHash(old, args.getOrDefault("password", ""));
        CompletableFuture<Set<UUID>> allowedFuture = resolveAllowList(args.getOrDefault("allow", ""));
        sky.commands().done(p, CompletableFuture.allOf(hash, allowedFuture).thenCompose(v -> {
            var next = new Warp(old == null ? UUID.randomUUID() : old.id(), island.id(), spot, listing,
                    new Warp.Access(hash.join(), allowedFuture.join(), until), old == null ? 0 : old.promoted(),
                    old == null ? 1 : old.revision() + 1, old == null ? 0 : old.visits(),
                    old == null ? System.currentTimeMillis() : old.createdAtMs());
            return sky.exclusive(island, actor, WarpsPlugin.MANAGE, () -> store.save(island, next));
        }));
    }

    private long parsePrice(String raw) {
        String clean = raw.strip();
        return clean.isEmpty() ? 0L : sky.parseMoney(clean);
    }

    private static int parseLockMinutes(String raw) {
        String clean = raw.strip();
        int minutes;
        try {
            minutes = clean.isEmpty() ? 0 : Integer.parseInt(clean);
        } catch (NumberFormatException ex) {
            throw new SkyProblem("errors.invalid");
        }
        if (minutes < 0 || minutes > 525_600) throw new SkyProblem("errors.invalid");
        return minutes;
    }

    private CompletableFuture<String> resolvePasswordHash(@Nullable Warp old, String password) {
        return switch (password) {
            case "" -> CompletableFuture.completedFuture(old == null ? "" : old.access().hash());
            case "-" -> CompletableFuture.completedFuture("");
            default -> plugin.get(PasswordHash.class).hash(password);
        };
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
        for (String name : names) lookups.add(resolveOneAllow(name));
        return CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new))
                .thenApply(v -> lookups.stream().map(CompletableFuture::join).collect(Collectors.toUnmodifiableSet()));
    }

    private CompletableFuture<UUID> resolveOneAllow(String name) {
        if (UUID_TEXT.matcher(name).matches()) return CompletableFuture.completedFuture(UUID.fromString(name));
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(online.getUniqueId());
        return sky.findPlayerByName(name).thenApply(id -> {
            if (id == null) throw new SkyProblem("errors.player", name);
            return id;
        });
    }
}

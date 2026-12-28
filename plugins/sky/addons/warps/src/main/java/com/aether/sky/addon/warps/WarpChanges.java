package com.aether.sky.addon.warps;

import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.addon.warps.WarpCommands.Mode;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Both command and form edits pay against the same validated revision under the island lock. */
record WarpChanges(WarpsPlugin plugin, SkyService sky) {
    private static final String MANAGE = WarpsPlugin.MANAGE;

    void set(Player p, Island island, String[] fields) {
        String name = fields[0];
        String category = fields.length == 1 ? "" : plugin.config().directory().category(fields[1]);
        var access = Warp.Access.PUBLIC.visible(plugin.config().directory().published());
        create(p, island, IslandSpot.capture(sky, island, p), new Warp.Listing(name, category, 0), access);
    }

    void create(Player p, Island island, IslandSpot spot, Warp.Listing listing, Warp.Access access) {
        var next = new Warp(UUID.randomUUID(), island.id(), spot, listing, access, 0, 1, 0, System.currentTimeMillis());
        submit(p, island, null, next);
    }

    void update(Player p, Island island, Warp w, Mode mode, String raw) {
        var gate = w.access();
        switch (mode) {
            case PASSWORD -> plugin.after(p, password(w, required(raw)), hash ->
                    submit(p, island, w, w.access(gate.password(hash))));
            case WHITELIST -> whitelist(p, island, w, raw);
            case PUBLIC -> submit(p, island, w, w.access(gate.visible(toggle(raw))));
            case LOCK -> submit(p, island, w, w.access(lock(gate, raw)));
            case MOVE -> submit(p, island, w, w.move(IslandSpot.capture(sky, island, p)));
            default -> submit(p, island, w, w.edit(listing(p, w, mode, required(raw)), gate));
        }
    }

    private Warp.Listing listing(Player p, Warp w, Mode mode, String value) {
        var old = w.listing();
        var cfg = plugin.config();
        var rules = cfg.directory();
        String label = old.label(), category = old.category(), icon = old.icon(), desc = old.description();
        long price = old.price();
        switch (mode) {
            case RENAME -> label = value;
            case CATEGORY -> category = rules.category(clear(value));
            case DESC -> desc = Warp.Listing.checkedDescription(clear(value), rules.descriptionLength());
            case COST -> price = cfg.visit().checked(sky.parseMoney(value));
            case ICON -> icon = plugin.icons.checked(p, value, rules);
            default -> throw new SkyProblem("errors.invalid");
        }
        return new Warp.Listing(label, category, price, desc, icon);
    }

    private static String clear(String value) { return value.equals("-") ? "" : value; }

    private static String required(String raw) {
        if (raw.isBlank()) throw new SkyProblem("errors.invalid");
        return raw;
    }

    static boolean toggle(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "on", "true" -> true;
            case "off", "false" -> false;
            default -> throw new SkyProblem("errors.invalid");
        };
    }

    static Warp.Access lock(Warp.Access old, String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "on" -> old.lock(true, old.lockedUntil());
            case "off" -> old.lock(false, old.lockedUntil());
            default -> old.lock(old.locked(), deadline(required(raw)));
        };
    }

    static long deadline(String raw) {
        int minutes;
        try {
            minutes = raw.isBlank() ? 0 : Integer.parseInt(raw.strip());
        } catch (NumberFormatException ex) {
            throw new SkyProblem("errors.invalid");
        }
        if (minutes < 0 || minutes > 525_600) throw new SkyProblem("errors.invalid");
        return minutes == 0 ? 0 : System.currentTimeMillis() + minutes * 60_000L;
    }

    CompletableFuture<String> password(@Nullable Warp old, String value) {
        if (value.length() > 64) throw new SkyProblem("errors.text");
        return switch (value) {
            case "" -> CompletableFuture.completedFuture(old == null ? "" : old.access().hash());
            case "-" -> CompletableFuture.completedFuture("");
            default -> plugin.get(PasswordHash.class).hash(value);
        };
    }

    private void whitelist(Player p, Island island, Warp warp, String raw) {
        String[] fields = raw.split(" +", 2);
        var access = warp.access();
        switch (fields[0].toLowerCase(Locale.ROOT)) {
            case "list" -> p.sendMessage(sky.message("addons.warp-allowed", plugin.state(access.whitelist()), names(access.allowed())));
            case "on", "off" -> submit(p, island, warp, warp.access(access.gate(toggle(raw))));
            case "add", "remove" -> {
                if (fields.length != 2) throw new SkyProblem("errors.invalid");
                boolean add = "add".equalsIgnoreCase(fields[0]);
                plugin.after(p, sky.resolvePlayerId(fields[1]), id -> submit(p, island, warp, warp.access(access.allow(id, add))));
            }
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    String names(Set<UUID> allowed) {
        return allowed.stream().map(id -> java.util.Objects.toString(sky.playerName(id), id.toString())).sorted()
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private void requireEditable(Player p, Island island, @Nullable Warp old, Warp next, WarpConfig cfg) {
        if (!cfg.directory().published() && next.access().published() && (old == null || !old.access().published())) {
            throw new SkyProblem("addons.warp-private");
        }
        if (next.listing().label().codePoints().anyMatch(Character::isWhitespace)) throw new SkyProblem("errors.text");
        if (!sky.allowed(island.id(), next.spot().world(), p.getUniqueId(), MANAGE)) throw new SkyProblem("errors.denied", MANAGE);
    }

    void submit(Player p, Island island, @Nullable Warp old, Warp next) {
        var cfg = plugin.config();
        requireEditable(p, island, old, next, cfg);
        long cost = cfg.fees().cost(old, next);
        var currency = sky.currency();
        String source = old == null ? next.spot().world() : old.spot().world();
        Consumer<Player> commit = viewer -> {
            var actor = viewer.getUniqueId();
            var write = sky.exclusiveMove(island, source, next.spot().world(), actor, MANAGE, () -> {
                if (cfg != plugin.config() || !currency.equals(sky.currency())) throw new SkyProblem("addons.stale");
                String action = old == null ? "warp_create" : "warp_update";
                return plugin.requireStore().save(island, next, update -> sky.purchase(actor, island, cost, action, update))
                        .thenRun(() -> {
                            plugin.audit(next, actor, action);
                            if (old != null && !old.access().allowed().equals(next.access().allowed())) {
                                sky.views().refresh(island.id());
                            }
                        });
            });
            sky.commands().done(viewer, write);
        };
        confirmEdit(p, old, next, cost, currency, commit);
    }

    private void confirmEdit(Player p, @Nullable Warp old, Warp next, long cost, CurrencyId currency, Consumer<Player> commit) {
        boolean endsSponsor = old != null && old.promoted() > System.currentTimeMillis() && next.promoted() == 0;
        if (cost == 0 && !endsSponsor) {
            commit.accept(p);
            return;
        }
        Component detail = cost == 0 ? Component.empty() : sky.message("menus.cost", sky.formatMoney(cost, currency));
        if (endsSponsor) {
            if (cost > 0) detail = detail.appendNewline();
            detail = detail.append(sky.message("addons.warp-end-sponsor"));
        }
        sky.commands().confirm(p, next.listing().label(), detail, commit);
    }

    void delete(Player p, Island island, Warp w) {
        var actor = p.getUniqueId();
        sky.commands().confirm(p, sky.text(p, "addons.remove-warp", w.listing().label()),
                Component.text(w.listing().label()), viewer -> sky.commands().done(viewer,
                        sky.exclusive(island, w.spot().world(), actor, MANAGE, () -> plugin.requireStore().remove(w)
                                .thenRun(() -> plugin.audit(w, actor, "warp_delete")))));
    }

    void sponsor(Player p, Island island, Warp warp, WarpConfig.Tier tier) {
        var cfg = plugin.config();
        var store = plugin.requireStore();
        var actor = p.getUniqueId();
        long now = System.currentTimeMillis();
        if (!store.publiclyOpen(warp, now)) throw new SkyProblem("addons.access");
        var slots = cfg.sponsor().slots();
        long wait = store.sponsors.earliestWaitSeconds(warp.id(), slots, now);
        if (slots == 0 || wait < 0) throw new SkyProblem("addons.promo-full");
        if (wait > 0) throw new SkyProblem("addons.warp-sponsor-wait", wait);
        cfg.sponsor().until(warp.promoted(), now, tier);
        var currency = sky.currency();
        String price = sky.formatMoney(tier.cost(), currency);
        String title = sky.text(p, "addons.promote", warp.listing().label(), price);
        sky.commands().confirm(p, title, sky.message("addons.warp-tier", tier.id(), tier.hours(), price),
                viewer -> sky.commands().done(viewer, sky.exclusive(island, warp.spot().world(), actor, MANAGE, () -> {
                    if (cfg != plugin.config() || store != plugin.requireStore() || !currency.equals(sky.currency())) {
                        throw new SkyProblem("addons.stale");
                    }
                    long time = System.currentTimeMillis();
                    if (!store.publiclyOpen(warp, time)) throw new SkyProblem("addons.access");
                    long until = cfg.sponsor().until(warp.promoted(), time, tier);
                    store.sponsors.reserve(warp.id(), cfg.sponsor().slots(), time);
                    return CompletableFuture.completedFuture(warp)
                            .thenCompose(w -> store.save(island, w.promote(until),
                                    update -> sky.purchase(actor, island, tier.cost(), "warp_sponsor", update)))
                            .whenComplete((v, error) -> store.sponsors.release(warp.id()))
                            .thenRun(() -> plugin.audit(warp, actor, "warp_sponsor"));
                })));
    }
}

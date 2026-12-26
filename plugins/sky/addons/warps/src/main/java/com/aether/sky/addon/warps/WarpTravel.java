package com.aether.sky.addon.warps;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.common.PasswordHash;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntSupplier;

final class WarpTravel {
    private final SkyService sky;
    private final WarpsPlugin plugin;
    private final WarpStore store;
    private final WarpPayouts payouts;
    private final IntSupplier taxSupplier;
    private final CooldownStore cooldowns;
    private final KeyedCoalescer.SingleFlight<UUID> travelers = new KeyedCoalescer.SingleFlight<>();

    WarpTravel(WarpsPlugin plugin, SkyService sky, WarpStore store, WarpPayouts payouts, IntSupplier taxSupplier) {
        this.plugin = plugin;
        this.sky = sky;
        this.store = store;
        this.payouts = payouts;
        this.taxSupplier = taxSupplier;
        cooldowns = plugin.get(CooldownStore.class);
    }

    boolean visible(UUID actor, Warp w) {
        Island own = sky.member(actor);
        return visible(actor, own == null ? null : own.id(), System.currentTimeMillis(), w);
    }

    boolean visible(UUID actor, @Nullable UUID ownIslandId, long now, Warp w) {
        Island island = sky.island(w.island());
        if (island == null || sky.banned(island.id(), actor)) return false;
        if (w.island().equals(ownIslandId)) return true;
        return !sky.locked(island.id(), w.spot().world()) && w.access().open(actor, now);
    }

    void offer(Player player, Warp w) {
        UUID actor = player.getUniqueId();
        if (!visible(actor, w)) throw new SkyProblem("addons.ineligible");
        Island own = sky.member(actor);
        boolean member = own != null && w.island().equals(own.id());
        boolean needPassword = w.access().hasPassword() && !member;
        boolean fav = store.favorite(actor, w.id());
        sky.views().open(player, "travel", Map.of(
                "id", w.id().toString(),
                "label", w.listing().label(),
                "version", String.valueOf(w.revision()),
                "category", w.listing().category(sky.text(player, "addons.category")),
                "price", member || w.listing().price() == 0L ? sky.text(player, "menus.free") : sky.formatMoney(w.listing().price()),
                "has_password", String.valueOf(needPassword),
                "fav_state", sky.text(player, fav ? "addons.warp-fav-on" : "addons.warp-fav-off")
        ));
    }

    void submit(Player player, Map<String, String> fields) {
        UUID actor = player.getUniqueId();
        Warp w = store.require(fields.get("id"));
        w.checkRevision(fields.get("version"));
        Island island = sky.island(w.island());
        if (island == null || !visible(actor, w)) throw new SkyProblem("addons.ineligible");
        String hash = w.access().hash();
        boolean needsCheck = !hash.isEmpty() && !island.sameIsland(sky.member(actor));
        if (needsCheck && !cooldowns.tryAcquire(actor, "sky.warp.auth", Duration.ofSeconds(3))) {
            throw new SkyProblem("errors.cooldown", 3);
        }
        sky.commands().done(player, travelers.run(actor, () -> {
            var auth = !needsCheck ? CompletableFuture.completedFuture(true)
                    : plugin.get(PasswordHash.class).verify(fields.getOrDefault("password", ""), hash);
            return auth.thenCompose(valid -> {
                if (!valid) throw new SkyProblem("addons.password");
                if (store.require(w.id()).revision() != w.revision() || !visible(actor, w)) {
                    throw new SkyProblem("addons.stale");
                }
                return travel(player, island, w);
            });
        }));
    }

    private CompletableFuture<Void> travel(Player p, Island island, Warp w) {
        UUID actor = p.getUniqueId();
        long fee = island.sameIsland(sky.member(actor)) ? 0L : w.listing().price();
        var payment = new WarpPayouts.Payment(UUID.randomUUID(), island.id(), island.owner(), actor,
                sky.currency(), fee, taxSupplier.getAsInt());
        return sky.spend(actor, null, fee, payment.coin(), "warp", chargeId -> {
            if (fee == 0L) return visit(p, actor, island, w);
            return payouts.prepare(payment, chargeId).thenCompose(v -> visit(p, actor, island, w))
                    .exceptionallyCompose(ex -> payouts.remove(payment).thenCompose(v -> CompletableFuture.failedFuture(ex)));
        }, s -> payouts.arrived(s, payment)).thenRun(() -> {
            if (fee > 0L) payouts.send(payment);
            try {
                store.recordVisit(w.id());
            } catch (RuntimeException ex) {
                plugin.getSLF4JLogger().error("Cannot count visit for {}", w.id(), ex);
            }
        });
    }

    private CompletableFuture<Void> visit(Player p, UUID actor, Island island, Warp w) {
        return sky.visit(p, island, w.spot().location(sky), () -> {
            var latest = store.entries.get(w.id());
            if (latest == null || latest.revision() != w.revision() || !visible(actor, latest)) {
                throw new SkyProblem("addons.stale");
            }
            return true;
        }).thenAccept(ok -> {
            if (!ok) throw new SkyProblem("cancelled");
        });
    }
}

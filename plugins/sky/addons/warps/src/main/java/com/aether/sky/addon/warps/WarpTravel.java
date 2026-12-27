package com.aether.sky.addon.warps;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntSupplier;

final class WarpTravel {
    record Offer(UUID token, UUID warp, long revision, UUID owner, boolean member, CurrencyId coin, long price, int tax) {
        boolean matches(Warp w, Island island, boolean currentMember, CurrencyId currency, int currentTax) {
            return warp.equals(w.id()) && revision == w.revision() && owner.equals(island.owner())
                    && member == currentMember && coin.equals(currency) && tax == currentTax
                    && price == (member ? 0L : w.listing().price());
        }
    }

    private final SessionRegistry sessions;
    private final SessionKey<Offer> offers;
    private final SkyService sky;
    private final WarpsPlugin plugin;
    private final WarpStore store;
    private final WarpPayouts payouts;
    private final IntSupplier taxSupplier;
    private final Cooldown authCooldown;
    private final KeyedCoalescer.SingleFlight<UUID> travelers = new KeyedCoalescer.SingleFlight<>();

    WarpTravel(WarpsPlugin plugin, SkyService sky, WarpStore store, WarpPayouts payouts, IntSupplier taxSupplier, ResourceScope scope) {
        sessions = plugin.get(SessionRegistry.class);
        offers = sessions.keys().register("aethersky_warps:offer", null, null, false, scope);
        this.plugin = plugin;
        this.sky = sky;
        this.store = store;
        this.payouts = payouts;
        this.taxSupplier = taxSupplier;
        authCooldown = plugin.get(CooldownStore.class).timer("sky:warp_auth");
    }

    boolean visible(UUID actor, Warp w) {
        Island own = sky.member(actor);
        return visible(actor, own == null ? null : own.id(), System.currentTimeMillis(), w);
    }

    boolean visible(UUID actor, @Nullable UUID ownIslandId, long now, Warp w) {
        return sky.island(w.island()) != null && accessible(actor, w.island().equals(ownIslandId), now, w);
    }

    private boolean accessible(UUID actor, boolean member, long now, Warp w) {
        if (sky.banned(w.island(), actor)) return false;
        if (member) return true;
        return !sky.locked(w.island(), w.spot().world()) && w.access().open(actor, now);
    }

    private AetherSession session(Player player) {
        var session = sessions.findOnline(player);
        if (session == null || plugin.requireTravel() != this) throw new SkyProblem("addons.stale");
        return session;
    }

    void offer(Player player, Warp w) {
        UUID actor = player.getUniqueId();
        var island = sky.island(w.island());
        if (island == null) throw new SkyProblem("addons.ineligible");
        boolean member = island.sameIsland(sky.member(actor));
        if (!accessible(actor, member, System.currentTimeMillis(), w)) throw new SkyProblem("addons.ineligible");
        var offer = new Offer(UUID.randomUUID(), w.id(), w.revision(), island.owner(), member, sky.currency(),
                member ? 0L : w.listing().price(), taxSupplier.getAsInt());
        session(player).set(offers, offer);
        boolean needPassword = w.access().hasPassword() && !member;
        boolean fav = store.favorite(actor, w.id());
        sky.views().open(player, "travel", Map.of(
                "id", w.id().toString(),
                "label", w.listing().label(),
                "offer", offer.token().toString(),
                "category", w.listing().category(sky.text(player, "addons.category")),
                "price", offer.price() == 0L ? sky.text(player, "menus.free") : sky.formatMoney(offer.price(), offer.coin()),
                "has_password", String.valueOf(needPassword),
                "fav_state", sky.text(player, fav ? "addons.warp-fav-on" : "addons.warp-fav-off")
        ));
    }

    private Island validate(Player player, Offer offer, Warp warp) {
        session(player);
        UUID actor = player.getUniqueId();
        var island = sky.island(warp.island());
        var own = sky.member(actor);
        if (island == null || !offer.matches(warp, island, island.sameIsland(own), sky.currency(), taxSupplier.getAsInt())
                || !accessible(actor, offer.member(), System.currentTimeMillis(), warp)) {
            throw new SkyProblem("addons.stale");
        }
        return island;
    }

    void submit(Player player, Map<String, String> fields) {
        UUID actor = player.getUniqueId();
        var session = session(player);
        Offer offer = session.get(offers);
        if (offer == null || !offer.token().toString().equals(fields.get("offer"))) throw new SkyProblem("addons.stale");
        Warp w = store.require(offer.warp());
        validate(player, offer, w);
        String hash = w.access().hash();
        boolean needsCheck = !hash.isEmpty() && !offer.member();
        sky.commands().done(player, travelers.run(actor, () -> {
            if (needsCheck) {
                long wait = authCooldown.acquireOrRemainingSeconds(actor, 3);
                if (wait == Cooldown.AT_CAPACITY) throw new SkyProblem("errors.cooldown-busy");
                if (wait > 0) throw new SkyProblem("errors.cooldown", wait);
            }
            if (!session.remove(offers, offer)) throw new SkyProblem("addons.stale");
            var auth = !needsCheck ? CompletableFuture.completedFuture(true)
                    : plugin.get(PasswordHash.class).verify(fields.getOrDefault("password", ""), hash);
            return auth.thenCompose(valid -> {
                if (!valid) throw new SkyProblem("addons.password");
                var latest = store.require(offer.warp());
                return travel(player, validate(player, offer, latest), latest, offer);
            });
        }));
    }

    private CompletableFuture<Void> travel(Player p, Island island, Warp w, Offer offer) {
        UUID actor = p.getUniqueId();
        long fee = offer.price();
        var payment = new WarpPayouts.Payment(UUID.randomUUID(), island.id(), island.owner(), actor,
                offer.coin(), fee, offer.tax());
        return sky.spend(actor, null, fee, payment.coin(), "warp", chargeId -> {
            if (fee == 0L) return visit(p, offer, island, w);
            return payouts.prepare(payment, chargeId).thenCompose(v -> visit(p, offer, island, w))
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

    private CompletableFuture<Void> visit(Player p, Offer offer, Island island, Warp w) {
        return sky.visit(p, island, w.spot().location(sky), () -> {
            validate(p, offer, store.require(offer.warp()));
            return true;
        }).thenAccept(ok -> {
            if (!ok) throw new SkyProblem("cancelled");
        });
    }
}

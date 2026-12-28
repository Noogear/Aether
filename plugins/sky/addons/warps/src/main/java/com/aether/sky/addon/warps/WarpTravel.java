package com.aether.sky.addon.warps;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.gameplay.cooldown.SessionCooldown;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

final class WarpTravel {
    record Offer(UUID token, UUID warp, long revision, UUID owner, boolean member, CurrencyId coin, long price, WarpConfig.VisitFee policy) {
        boolean matches(Warp w, Island island, boolean currentMember, CurrencyId currency, WarpConfig.VisitFee currentPolicy) {
            return warp.equals(w.id()) && revision == w.revision() && owner.equals(island.owner())
                    && member == currentMember && coin.equals(currency) && policy.equals(currentPolicy)
                    && price == (member ? 0L : policy.price(w));
        }
    }

    private final SessionRegistry sessions;
    private final SessionKey<Offer> offers;
    private final SkyService sky;
    private final WarpsPlugin plugin;
    private final WarpStore store;
    private final WarpPayouts payouts;
    private final Supplier<WarpConfig> config;
    private final Cooldown authCooldown;
    private final Cooldown visits, random;
    private final SessionKey<Passwords> passwords;
    private final KeyedCoalescer.SingleFlight<UUID> travelers = new KeyedCoalescer.SingleFlight<>();

    WarpTravel(WarpsPlugin plugin, SkyService sky, WarpStore store, WarpPayouts payouts, Supplier<WarpConfig> config, ResourceScope scope) {
        sessions = plugin.get(SessionRegistry.class);
        offers = sessions.keys().register("aethersky_warps:offer", null, null, false, scope);
        this.plugin = plugin;
        this.sky = sky;
        this.store = store;
        this.payouts = payouts;
        this.config = config;
        // Pair cardinality can exceed the player count. Keep it out of the host's player budget.
        visits = scope.own(new CooldownStore(65_536)).timer("sky:warp_visit");
        passwords = sessions.keys().register("aethersky_warps:passwords", ignored -> new Passwords(), null, false, scope);
        authCooldown = plugin.get(CooldownStore.class).timer("sky:warp_auth");
        random = plugin.get(CooldownStore.class).timer("sky:warp_random");
    }

    void random(Player player, String category, String defaultName) {
        UUID actor = player.getUniqueId();
        long wait = random.acquireOrRemainingSeconds(actor, 3);
        if (wait == Cooldown.AT_CAPACITY) throw new SkyProblem("errors.cooldown-busy");
        if (wait > 0) throw new SkyProblem("errors.cooldown", wait);
        var rows = store.ranking.publicVisits();
        if (rows.isEmpty()) throw new SkyProblem("addons.empty");
        var rng = java.util.concurrent.ThreadLocalRandom.current();
        // Uniform rejection sampling on the common path, then a uniform reservoir for sparse categories.
        long now = System.currentTimeMillis();
        for (int i = 0; i < 8; i++) {
            var warp = store.entries.get(rows.get(rng.nextInt(rows.size())).id());
            if (eligible(warp, actor, category, defaultName, now)) {
                offer(player, warp);
                return;
            }
        }
        // A sparse category may require a full scan. Never perform that scan on the player's region thread.
        var scan = CompletableFuture.supplyAsync(() -> sample(actor, rows, category, defaultName, now), plugin.scheduler()::runAsync);
        plugin.after(player, scan, id -> {
            var chosen = store.require(id);
            if (!eligible(chosen, actor, category, defaultName, System.currentTimeMillis())) throw new SkyProblem("addons.stale");
            offer(player, chosen);
        });
    }

    private UUID sample(UUID actor, List<WarpRanking.Row> rows, String category, String defaultName, long now) {
        var rng = java.util.concurrent.ThreadLocalRandom.current();
        Warp selected = null;
        int count = 0;
        for (var row : rows) {
            var warp = store.entries.get(row.id());
            if (eligible(warp, actor, category, defaultName, now) && rng.nextInt(++count) == 0) selected = warp;
        }
        if (selected == null) throw new SkyProblem("addons.empty");
        return selected.id();
    }

    private boolean eligible(@Nullable Warp w, UUID actor, String category, String defaultName, long now) {
        return w != null && (!config.get().visit().enabled() || w.listing().price() == 0)
                && (category.isBlank() || category.equalsIgnoreCase(w.listing().category(defaultName)))
                && store.publiclyOpen(w, now) && !sky.trusted(w.island(), actor) && !sky.banned(w.island(), actor);
    }

    boolean visible(UUID actor, Warp w) {
        Island own = sky.member(actor);
        return visible(actor, own == null ? null : own.id(), System.currentTimeMillis(), w);
    }

    boolean visible(UUID actor, @Nullable UUID ownIslandId, long now, Warp w) {
        if (sky.island(w.island()) == null || sky.banned(w.island(), actor)) return false;
        if (w.island().equals(ownIslandId)) return true;
        var rules = config.get().directory();
        if (!rules.published() || !w.access().published() || !rules.active(sky, w.island(), now)) return false;
        if (rules.hideLocked() && (w.access().locked(now) || sky.locked(w.island(), w.spot().world()))) return false;
        return rules.showRestricted() || (!w.access().hasPassword() && !w.access().whitelist());
    }

    private void requireAccess(UUID actor, boolean member, Warp w) {
        if (sky.banned(w.island(), actor)) throw new SkyProblem("addons.warp-banned");
        if (member) return;
        long now = System.currentTimeMillis();
        var rules = config.get().directory();
        if (!rules.published() || !w.access().published()) throw new SkyProblem("addons.warp-private");
        if (!rules.active(sky, w.island(), now)) throw new SkyProblem("addons.ineligible");
        if (sky.locked(w.island(), w.spot().world())) throw new SkyProblem("errors.locked");
        if (w.access().locked(now)) throw new SkyProblem("addons.warp-locked");
        if (!w.access().open(actor, now)) throw new SkyProblem("addons.warp-whitelist");
    }

    private AetherSession session(Player player) {
        var session = sessions.findOnline(player);
        if (session == null || plugin.requireTravel() != this) throw new SkyProblem("addons.stale");
        return session;
    }

    void offer(Player player, Warp w) { offer(player, w, null); }

    void offer(Player player, Warp w, @Nullable String inline) {
        UUID actor = player.getUniqueId();
        var island = sky.island(w.island());
        if (island == null) throw new SkyProblem("addons.ineligible");
        boolean member = island.sameIsland(sky.member(actor));
        requireAccess(actor, member, w);
        var policy = config.get().visit();
        var offer = new Offer(UUID.randomUUID(), w.id(), w.revision(), island.owner(), member, sky.currency(),
                member ? 0L : policy.price(w), policy);
        var session = session(player);
        session.set(offers, offer);
        boolean needPassword = needsPassword(session, w, member);
        if (inline != null && (!needPassword || !inline.isBlank())) {
            if (inline.length() > 64) throw new SkyProblem("errors.text");
            if (offer.price() == 0) {
                submit(player, Map.of("offer", offer.token().toString(), "password", inline));
                return;
            }
            if (needPassword) {
                var auth = verify(actor, inline, w.access().hash());
                plugin.after(player, auth, valid -> {
                    if (!session.remove(offers, offer)) throw new SkyProblem("addons.stale");
                    if (!valid) throw new SkyProblem("addons.password");
                    validate(player, offer, store.require(w.id()));
                    session.getOrCreate(passwords).remember(w.id(), w.access().hash());
                    offer(player, w);
                });
                return;
            }
        }
        confirm(player, w, offer, needPassword);
    }

    private void confirm(Player player, Warp w, Offer offer, boolean needPassword) {
        boolean fav = store.favorite(player.getUniqueId(), w.id());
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
        if (island == null || !offer.matches(warp, island, island.sameIsland(own), sky.currency(), config.get().visit())) {
            throw new SkyProblem("addons.stale");
        }
        requireAccess(actor, offer.member(), warp);
        return island;
    }

    private CompletableFuture<Boolean> verify(UUID actor, String password, String hash) {
        if (password.length() > 64) throw new SkyProblem("errors.text");
        long wait = authCooldown.acquireOrRemainingSeconds(actor, 3);
        if (wait == Cooldown.AT_CAPACITY) throw new SkyProblem("errors.cooldown-busy");
        if (wait > 0) throw new SkyProblem("errors.cooldown", wait);
        return plugin.get(PasswordHash.class).verify(password, hash);
    }

    void submit(Player player, Map<String, String> fields) {
        UUID actor = player.getUniqueId();
        var session = session(player);
        Offer offer = session.get(offers);
        if (offer == null || !offer.token().toString().equals(fields.get("offer"))) throw new SkyProblem("addons.stale");
        Warp w = store.require(offer.warp());
        validate(player, offer, w);
        String hash = w.access().hash();
        boolean needsCheck = needsPassword(session, w, offer.member());
        sky.commands().done(player, travelers.run(actor, () -> {
            if (!session.remove(offers, offer)) throw new SkyProblem("addons.stale");
            var auth = !needsCheck ? CompletableFuture.completedFuture(true)
                    : verify(actor, fields.getOrDefault("password", ""), hash);
            return auth.thenCompose(valid -> {
                if (!valid) throw new SkyProblem("addons.password");
                var latest = store.require(offer.warp());
                var island = validate(player, offer, latest);
                if (needsCheck) session.getOrCreate(passwords).remember(w.id(), hash);
                return travel(player, island, latest, offer);
            });
        }));
    }

    private CompletableFuture<Void> travel(Player p, Island island, Warp w, Offer offer) {
        UUID actor = p.getUniqueId();
        long fee = offer.price();
        var payment = new WarpPayouts.Payment(UUID.randomUUID(), island.id(), island.owner(), actor,
                offer.coin(), fee, offer.policy().taxPpm(), fee > 0 && WarpPayouts.depositToBank(offer.policy(), offer.coin()));
        return sky.spend(actor, null, fee, payment.coin(), "warp", chargeId -> {
            if (fee == 0L) return visit(p, offer, island, w);
            return payouts.prepare(payment, chargeId).thenCompose(v -> visit(p, offer, island, w))
                    .exceptionallyCompose(ex -> payouts.cancel(payment).thenCompose(v -> CompletableFuture.failedFuture(ex)));
        }, s -> payouts.arrived(s, payment)).thenRun(() -> {
            if (fee > 0L) payouts.send(payment);
            try {
                if (countVisit(visits, actor, w.id(), offer.member() || sky.trusted(island.id(), actor),
                        config.get().visitCooldownMinutes())) store.recordVisit(w.id());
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

    static boolean countVisit(Cooldown visits, UUID actor, UUID warp, boolean trusted, int minutes) {
        if (trusted) return false;
        if (minutes == 0) return true;
        UUID pair = new UUID(actor.getMostSignificantBits() ^ warp.getLeastSignificantBits(),
                actor.getLeastSignificantBits() ^ Long.rotateLeft(warp.getMostSignificantBits(), 17));
        return visits.tryAcquire(pair, TimeUnit.MINUTES.toNanos(minutes));
    }

    private boolean needsPassword(AetherSession session, Warp warp, boolean member) {
        if (member || !warp.access().hasPassword()) return false;
        var cached = session.get(passwords);
        return cached == null || !cached.valid(warp.id(), warp.access().hash());
    }

    static final class Passwords {
        private record Verified(String hash, SessionCooldown valid) {}
        private final LinkedHashMap<UUID, Verified> entries = new LinkedHashMap<>();

        synchronized void remember(UUID id, String hash) {
            var timer = new SessionCooldown();
            timer.set(TimeUnit.MINUTES.toNanos(30));
            entries.putLast(id, new Verified(hash, timer));
            if (entries.size() > 32) entries.pollFirstEntry();
        }

        synchronized boolean valid(UUID id, String hash) {
            var entry = entries.get(id);
            return entry != null && entry.valid.active() && entry.hash.equals(hash);
        }
    }
}
